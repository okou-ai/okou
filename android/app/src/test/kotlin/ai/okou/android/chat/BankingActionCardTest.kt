package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.BankingWorkspaceStatusGrantStatus
import ai.okou.android.api.generated.SaveBankingGrantRequest
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.resolvePalette
import ai.okou.android.withKeyboardInput
import ai.okou.android.withTouchModeDisabled
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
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
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class BankingAccountRefreshTest : BankingActionCardFixture() {

    @Test
    fun liveAccountReorderingKeepsKeyboardFocusWithTheAccountIdentity() = withTouchModeDisabled {
        withBankingSession { api, store ->
            api.addSecondAccount("Second checking")
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes)
            openSelectAccounts()
            compose.waitForIdle()
            requestFocus("Second checking")
            api.status =
                api.status.copy(
                    connection =
                        api.status.connection!!.copy(
                            accounts = api.status.connection!!.accounts.reversed(),
                        ),
                )
            emitChange(changes)
            compose.waitUntil(5_000) {
                text("Second checking").fetchSemanticsNode().boundsInRoot.top <
                    text("Business checking").fetchSemanticsNode().boundsInRoot.top
            }
            text("Second checking").assertIsFocused()
        }
    }

    @Test
    fun openAccountReviewReturnsToSelectionWhenTheGrantExpiresElsewhere() =
        withBankingSession({ it.status = bankingStatusFixture(granted = true) }) { api, store ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes)
            openManage()
            text("Revoke").assertIsDisplayed().performClick()
            text("Revoke banking access?").assertIsDisplayed()
            api.status =
                api.status.copy(
                    grant =
                        api.status.grant!!.copy(status = BankingWorkspaceStatusGrantStatus.EXPIRED),
                )
            emitChange(changes)
            waitForText("Access expired")
            text("Revoke banking access?").assertDoesNotExist()
            api.status = api.status.copy(session = bankingStatusFixture(pending = true).session)
            emitChange(changes)
            waitForText("Waiting for bank connection…")
            api.status = api.status.copy(session = null)
            emitChange(changes)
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
        val expiresAt
            get() = (instant + lifetime).toString()

        override fun now() = instant

        fun reachDeadline() {
            instant += lifetime
        }

        fun checkingGrant() =
            bankingStatusFixture(granted = true).let { initial ->
                val connection = checkNotNull(initial.connection)
                val checking = connection.accounts.single()
                val savings = checking.copy(id = BANK_REPAIR_ACCOUNT, name = "Savings")
                initial.copy(
                    connection = connection.copy(accounts = listOf(checking, savings)),
                    grant = checkNotNull(initial.grant).copy(expiresAt = expiresAt),
                )
            }
    }

    @Test
    fun changeAtDeadlineDoesNotCarryExpiredAccountsIntoANewGrant() {
        val clock = GrantClock()
        withBankingSession({ it.status = clock.checkingGrant() }) { api, store ->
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
            assertTrue(api.composer.inputs.isEmpty())
        }
    }

    @Test
    fun deadlineClosesRevokeAndRejectsConfirmation() {
        val clock = GrantClock()
        val initial = bankingStatusFixture(granted = true)
        val grant = checkNotNull(initial.grant)
        withBankingSession({
            it.status = initial.copy(grant = grant.copy(expiresAt = clock.expiresAt))
        }) { api, store ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes, clock = clock)
            openManage()
            clickText("Revoke")
            text("Revoke banking access?").assertIsDisplayed()
            // The server has replaced the grant. Confirm at the deadline.
            val newer = grant.copy(purpose = "Review tax records")
            api.status = initial.copy(grant = newer)
            compose.onAllNodesWithText("Revoke").onLast().assertIsEnabled().performSemanticsAction(
                SemanticsActions.OnClick,
            ) {
                clock.reachDeadline()
                assertTrue(it())
            }
            waitForText("Access expired")
            text("Revoke banking access?").assertDoesNotExist()
            text("Continue").assertDoesNotExist()
            text("Allow access").assertIsNotEnabled()
            text("Business checking").assertIsOff()
            assertEquals(newer, api.status.grant)
            assertTrue(api.requests.none { it.method == "POST" })
        }
    }

    @Test
    fun revokeConfirmationSurvivesSheetRecreation() =
        withBankingSession({ it.status = bankingStatusFixture(granted = true) }) { api, store ->
            val showOverlay = mutableStateOf(true)
            render(api, store, showOverlay = { showOverlay.value })
            openManage()
            text("Revoke").assertIsDisplayed().performClick()
            text("Revoke banking access?").assertIsDisplayed()

            // Recreate the overlay host against the same ViewModelStore.
            compose.runOnIdle { showOverlay.value = false }
            compose.waitForIdle()
            text("Revoke banking access?").assertDoesNotExist()
            compose.runOnIdle { showOverlay.value = true }
            compose.waitForIdle()
            text("Revoke banking access?").assertIsDisplayed()

            compose.onAllNodesWithText("Revoke").onLast().performClick()
            waitForText("Allow access")
            assertTrue(api.requests.any { it.path == "/api/banking/workspace/grant/revoke" })
        }

    @Test
    fun connectBankIsolatesPendingFocusAndSwapToTriggeringCard() = compose.withKeyboardInput {
        withHeldWriteSession({ it.status = bankingStatusFixture(connected = false) }) {
            api,
            store,
            gate ->
            renderActionCards(api, store) { cards ->
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    Column {
                        BankingActionCard(
                            bankingBlock,
                            "message-1",
                            Modifier.testTag("banking-card-1"),
                        )
                        BankingActionCard(
                            bankingBlock,
                            "message-2",
                            Modifier.testTag("banking-card-2"),
                        )
                    }
                }
            }
            val inCard1 = hasAnyAncestor(hasTestTag("banking-card-1"))
            val inCard2 = hasAnyAncestor(hasTestTag("banking-card-2"))
            val card1Connect = hasText("Connect bank") and hasClickAction() and inCard1
            val card2Connect = hasText("Connect bank") and hasClickAction() and inCard2
            compose.waitUntilAtLeastOneExists(card1Connect, 5_000)
            compose.waitUntilAtLeastOneExists(card2Connect, 5_000)

            requestFocus(card1Connect)
            compose.onNode(card1Connect).performClick()
            gate.awaitEntered()

            val card1Connecting =
                hasText("Starting bank connection…") and hasClickAction() and inCard1
            compose.waitUntilAtLeastOneExists(card1Connecting, 5_000)
            compose.onNode(card1Connecting).assertIsNotEnabled().assertIsFocused()
            assertEquals(
                1,
                compose
                    .onAllNodes(hasText("Starting bank connection…") and inCard1)
                    .fetchSemanticsNodes()
                    .size,
            )
            compose.onNode(card2Connect).assertIsNotEnabled().assert(isNotFocusable())
        }
    }
}

abstract class BankingActionCardFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    internal val inSheet: SemanticsMatcher = hasAnyAncestor(isDialog())

    internal class LatchGate(private val timeoutSeconds: Long = 5) {
        private val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)

        fun block() {
            entered.countDown()
            assertTrue(release.await(timeoutSeconds, TimeUnit.SECONDS))
        }

        fun awaitEntered() {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        }

        fun isEntered(): Boolean = entered.count == 0L

        fun release() {
            release.countDown()
        }
    }

    internal fun withBankingSession(
        configure: (BankingApiFixture) -> Unit = {},
        block: (BankingApiFixture, ViewModelStore) -> Unit,
    ) {
        BankingApiFixture().use { api ->
            configure(api)
            val store = ViewModelStore()
            try {
                block(api, store)
            } finally {
                compose.runOnUiThread { store.clear() }
            }
        }
    }

    internal fun withHeldSession(
        timeoutSeconds: Long = 5,
        configure: (BankingApiFixture, LatchGate) -> Unit,
        block: (BankingApiFixture, ViewModelStore, LatchGate) -> Unit,
    ) {
        val gate = LatchGate(timeoutSeconds)
        withBankingSession({ api -> configure(api, gate) }) { api, store ->
            try {
                block(api, store, gate)
            } finally {
                gate.release()
            }
        }
    }

    internal fun withHeldWriteSession(
        configure: (BankingApiFixture) -> Unit = {},
        timeoutSeconds: Long = 5,
        block: (BankingApiFixture, ViewModelStore, LatchGate) -> Unit,
    ) =
        withHeldSession(
            timeoutSeconds,
            { api, gate ->
                configure(api)
                api.beforeWrite = gate::block
            },
            block,
        )

    internal fun renderActionCards(
        api: BankingApiFixture,
        store: ViewModelStore,
        changes: Flow<Unit> = emptyFlow(),
        clock: Clock = Clock.System,
        history: StateFlow<ConversationUiState>? = null,
        onModel: (BankingActionModel) -> Unit = {},
        content: @Composable (ConversationActionCards) -> Unit,
    ) {
        val owner =
            object : ViewModelStoreOwner {
                override val viewModelStore = store
            }
        compose.setContent {
            val cards =
                viewModel(viewModelStoreOwner = owner) {
                    ConversationActionCards.forTesting(
                        changes.map { ChatChanges(bankingAccess = true) },
                    ) { scope ->
                        ConversationActionCardStores(
                            bankingActions =
                                BankingActionModel(
                                    api.service,
                                    api.composer.service,
                                    {},
                                    { throw it },
                                    scope,
                                    clock,
                                    history = history,
                                ),
                        )
                    }
                }
            onModel(checkNotNull(cards.bankingActions))
            OkouTheme(dark = false) { content(cards) }
        }
    }

    internal fun render(
        api: BankingApiFixture,
        store: ViewModelStore,
        changes: Flow<Unit> = emptyFlow(),
        clock: Clock = Clock.System,
        lifecycleOwner: LifecycleOwner = compose.activity,
        history: StateFlow<ConversationUiState>? = null,
        onModel: (BankingActionModel) -> Unit = {},
        showCard: () -> Boolean = { true },
        showOverlay: () -> Boolean = { true },
        unavailable: () -> Unit = {},
    ) {
        renderActionCards(api, store, changes, clock, history, onModel) { cards ->
            CompositionLocalProvider(
                LocalLifecycleOwner provides lifecycleOwner,
                LocalConversationActionCards provides cards,
                LocalConversationBrowserUnavailable provides unavailable,
            ) {
                if (showOverlay()) ConversationCardOverlayHost(cards)
                if (showCard()) BankingActionCard(bankingBlock, "message")
            }
        }
    }

    internal fun text(label: String) = compose.onNodeWithText(label)

    internal fun clickText(label: String) {
        text(label).performClick()
    }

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
        compose.onAllNodesWithText("Revoke").onLast().performClick()
    }

    internal fun reopenActivity(beforeResume: () -> Unit) {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        beforeResume()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    internal fun waitForText(text: String) {
        compose.waitUntilAtLeastOneExists(hasText(text), 5_000)
    }

    internal fun waitForTextCount(text: String, count: Int) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().size == count
        }
    }

    internal fun emitChange(changes: MutableSharedFlow<Unit>) {
        compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
    }

    internal fun requestFocus(matcher: SemanticsMatcher) {
        compose.onNode(matcher).performSemanticsAction(SemanticsActions.RequestFocus) {
            assertTrue(it())
        }
        compose.onNode(matcher).assertIsFocused()
    }

    internal fun requestFocus(text: String) = requestFocus(hasText(text))

    internal fun BankingApiFixture.addSecondAccount(name: String) {
        val connection = status.connection!!
        val extra = connection.accounts.first().copy(id = BANK_REPAIR_ACCOUNT, name = name)
        status = status.copy(connection = connection.copy(accounts = connection.accounts + extra))
    }

    internal fun BankingApiFixture.savedGrant(): SaveBankingGrantRequest =
        Json.decodeFromString(
            requests.single { it.path == "/api/banking/workspace/grant" }.body.clone().readUtf8(),
        )
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class BankingActionCardTest : BankingActionCardFixture() {
    @Test
    fun connectLaunchesOnceAndUnsafeProviderUrlsUseTheConversationFeedback() =
        withBankingSession({ it.status = bankingStatusFixture(connected = false) }) { api, store ->
            val unavailable = AtomicInteger()
            render(api, store) { unavailable.incrementAndGet() }
            waitForText("Connect bank")
            clickText("Connect bank")
            waitForText("Waiting for bank connection…")
            text("Connect bank").assertIsEnabled()
            text("Select accounts").assertDoesNotExist()
            assertEquals(
                "https://connect.finicity.com/fixture",
                shadowOf(compose.activity).nextStartedActivity.dataString,
            )
            val connectBody =
                api.requests
                    .single { it.path == "/api/banking/workspace/connect-sessions" }
                    .body
                    .clone()
                    .readUtf8()
            assertTrue(connectBody.contains("\"connect\""))
            assertFalse(connectBody.contains("institutionLoginId"))
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            reopenActivity { api.readStatus = 400 }
            waitForText("Couldn’t load banking access.")
            text("Connect bank").assertIsEnabled()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            api.readStatus = 200
            api.connectUrl = "https://credential@connect.finicity.com/fixture"
            clickText("Connect bank")
            waitForText("Couldn’t start bank connection. Try again.")
            assertEquals(1, unavailable.get())
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }

    @Test
    fun pendingBankReadLeavesTheNativeCardVisible() =
        withHeldSession(10, { api, gate -> api.beforeRead = gate::block }) { api, store, gate ->
            render(api, store)
            compose.waitUntil(5_000) { gate.isEntered() }
            compose.onNodeWithTag("banking-action-card").assertIsDisplayed()
            text("Personal banking access").assertIsDisplayed()
            text(BANK_REASON).assertIsDisplayed()
            gate.release()
            waitForText("Select accounts")
            text("Select accounts").assertIsEnabled()
        }

    @Test
    fun accountSelectionDurationAndExplicitContinueUseTheRealTransport() =
        withHeldWriteSession(timeoutSeconds = 10) { api, store, gate ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val visible = mutableStateOf(true)
            render(api, store, changes, showCard = { visible.value })
            openSelectAccounts()
            text("Business checking").assertIsOff()
            clickText("7 days")
            clickText("24 hours")
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
            api.addSecondAccount("Savings")
            emitChange(changes)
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
            gate.release()
            assertEquals(
                SaveBankingGrantRequest(
                    listOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_24H,
                    BANK_REASON,
                ),
                api.savedGrant(),
            )
            waitForText("Accounts with access: 1")
            assertTrue(api.composer.inputs.isEmpty())
            waitForText("Continue")
            compose
                .onAllNodesWithText("Continue")
                .onLast()
                .assertIsEnabled()
                .assertIsDisplayed()
                .performClick()
            compose.waitForIdle()
            waitForText("Follow-up sent")
            assertTrue(compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isEmpty())
            assertEquals(1, api.composer.inputs.size)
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
        withBankingSession { api, store ->
            val initial = bankingStatusFixture(granted = true, repair = true)
            val connection = initial.connection!!
            val checking = connection.accounts.first()
            val savings = connection.accounts.last().copy(repairRequired = false)
            val grant = initial.grant!!.copy(accountIds = listOf(checking.id, savings.id))
            api.status = initial.copy(grant = grant)
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes)
            openManage()
            clickText("Change")
            text("Business checking").assertIsOn()
            clickText("7 days")
            clickText("1 hour")

            val repaired =
                bankingStatusFixture().connection!!.copy(accounts = listOf(checking, savings))
            api.status = initial.copy(connection = repaired, grant = grant)
            emitChange(changes)
            waitForText("Savings")
            text("Savings").assertIsOff().performClick()
            api.status =
                initial.copy(
                    connection = repaired.copy(accounts = listOf(savings)),
                    grant = null,
                )
            emitChange(changes)
            compose.waitUntilDoesNotExist(hasText("Business checking"), 5_000)
            text("Savings").assertIsOn()

            api.status = initial.copy(connection = repaired, grant = grant)
            emitChange(changes)
            waitForText("Business checking")
            text("Business checking").assertIsOff()
            text("Savings").assertIsOn()
            clickText("Allow access")
            waitForText("Change")
            assertEquals(
                SaveBankingGrantRequest(
                    listOf(savings.id),
                    SaveBankingGrantRequestDuration.VALUE_1H,
                    BANK_REASON,
                ),
                api.savedGrant(),
            )
        }

    @Test
    fun revokeRequiresTheDestructiveConfirmationAndKeepsHealthyAccountsSeparate() =
        withBankingSession({
            it.status = bankingStatusFixture(granted = true, repair = true)
        }) { api, store ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes)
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
            compose.onAllNodesWithText("Revoke").onLast().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Revoke").fetchSemanticsNodes().isEmpty() &&
                    text("Allow access").isDisplayed()
            }
            assertEquals(BankingWorkspaceStatusGrantStatus.REVOKED, api.status.grant?.status)
            text("Business checking").assertIsDisplayed().assertIsOff()
            text("Allow access").assertIsNotEnabled()
            text("Savings").assertDoesNotExist()

            val repaired = api.status.connection!!.accounts.map { it.copy(repairRequired = false) }
            api.status =
                api.status.copy(
                    connection = bankingStatusFixture().connection!!.copy(accounts = repaired),
                )
            emitChange(changes)
            waitForText("Savings")
            text("Savings").assertIsOff().performClick()
            clickText("Allow access")
            waitForText("Change")
            assertEquals(listOf(BANK_REPAIR_ACCOUNT), api.savedGrant().accountIds)
            assertTrue(api.composer.inputs.isEmpty())
        }

    @Test
    fun loadFailureRecoversWithoutManualRetryAndDisabledBankingBecomesUnavailable() =
        withBankingSession({ it.readStatus = 400 }) { api, store ->
            render(api, store)
            waitForText("Couldn’t load banking access.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Couldn’t load banking access.", useUnmergedTree = true)
                .assertTextColor(colors.onSurfaceVariant)
            text("Try again").assertDoesNotExist()
            reopenActivity { api.readStatus = 403 }
            waitForText("Action unavailable")
            compose.onNodeWithTag("conversation_unavailable_action_card").assertIsDisplayed()
        }

    @Test
    fun dismissingAccountReviewReturnsKeyboardFocusToOriginatingAction() =
        compose.withKeyboardInput {
            withBankingSession { api, store ->
                render(api, store)
                waitForText("Select accounts")
                requestFocus("Select accounts")
                text("Select accounts").performKeyInput { pressKey(Key.Enter) }
                waitForText("Allow access")
                text("Cancel").performSemanticsAction(SemanticsActions.OnClick)
                waitForTextCount("Allow access", 0)
                text("Select accounts").assertIsFocused()
            }
        }

    @Test
    fun cardAndSheetShowAccountCountAndExpiryOnlyForTheRequestedPurpose() =
        withBankingSession({
            val status = bankingStatusFixture(granted = true)
            it.status = status.copy(grant = status.grant!!.copy(purpose = "Review tax records"))
        }) { api, store ->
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
            compose.waitUntilAtLeastOneExists(hasText("Continue") and inSheet, 5_000)
            val polite =
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            compose.onNode(activeCount and inSheet).assertIsDisplayed().assert(polite)
            compose.onNode(expires and inSheet).assertIsDisplayed().assert(polite)
            clickText("Cancel")
            compose.onNode(activeCount).assertIsDisplayed().assert(polite)
            compose.onNode(expires).assertIsDisplayed().assert(polite)
        }

    @Test
    fun sentFollowupShowsOnlyManageAndCountsOnlyHealthyGrantedAccounts() =
        withBankingSession({
            val base = bankingStatusFixture(granted = true, repair = true)
            it.status =
                base.copy(
                    grant =
                        base.grant!!.copy(
                            accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT),
                            expiresAt = "not-an-iso-instant",
                        ),
                )
        }) { api, store ->
            render(api, store)
            waitForText("Continue")
            text("Accounts with access: 1").assertIsDisplayed()
            clickText("Continue")
            waitForText("Follow-up sent")
            text("Manage").assertIsDisplayed()
            text("Select accounts").assertDoesNotExist()
        }

    @Test
    fun transcriptRejectionSettlesFailedSendInCardAndOpenSheet() =
        withBankingSession({
            it.status = bankingStatusFixture(granted = true)
            it.failFollowupWithUnavailable()
        }) { api, store ->
            val history = MutableStateFlow(ConversationUiState())
            val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
            render(api, store, history = history)
            waitForText("Continue")
            clickText("Continue")
            waitForText("Couldn’t send the follow-up.")
            text("Continue").assertIsEnabled()
            text("Check status").assertDoesNotExist()
            clickText("Manage")
            waitForText("Revoke")
            compose.runOnIdle {
                history.value =
                    historyWithInput(
                        bankingRequest.threadId,
                        key.clientEventId,
                        FollowupDelivery.Rejected,
                    )
            }
            waitForTextCount("Follow-up rejected", 2)
            text("Check status").assertDoesNotExist()
            text("Continue").assertDoesNotExist()
            text("Revoke").assertIsEnabled()
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
            assertTrue(api.requests.all { it.method == "GET" })
        }

    @Test
    fun failedFollowupRemainsRetryableInSheetAndFailedRevokeStaysOnSummary() =
        withBankingSession({ it.status = bankingStatusFixture(granted = true) }) { api, store ->
            val originalHandler = api.composer.chats.commandResponse
            api.failFollowupWithUnavailable()
            render(api, store)
            openManage()
            waitForText("Revoke")
            api.mutationStatus = 400
            confirmRevoke()
            waitForText("Couldn’t revoke banking access. Try again.")
            waitForTextCount("Continue", 2)
            text("Allow access").assertDoesNotExist()
            text("Change").assertIsDisplayed()

            compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
            waitForText("Couldn’t send the follow-up.")
            text("Check status").assertDoesNotExist()
            waitForTextCount("Continue", 2)
            api.composer.chats.commandResponse = originalHandler
            compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
            waitForTextCount("Follow-up sent", 2)
            text("Continue").assertDoesNotExist()
        }

    @Test
    fun failedFollowupDoesNotMaskWriteFailureOrGrantExpiry() =
        withBankingSession({
            it.status = bankingStatusFixture(granted = true)
            it.failFollowupWithUnavailable()
        }) { api, store ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes)
            waitForText("Continue")
            clickText("Continue")
            waitForText("Couldn’t send the follow-up.")
            clickText("Manage")
            waitForText("Revoke")

            api.mutationStatus = 400
            confirmRevoke()
            waitForTextCount("Couldn’t revoke banking access. Try again.", 2)
            text("Couldn’t send the follow-up.").assertDoesNotExist()

            compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
            waitForTextCount("Couldn’t send the follow-up.", 2)

            api.status =
                api.status.copy(
                    grant =
                        api.status.grant!!.copy(status = BankingWorkspaceStatusGrantStatus.EXPIRED),
                )
            emitChange(changes)
            waitForTextCount("Access expired", 2)
            text("Couldn’t send the follow-up.").assertDoesNotExist()

            api.mutationStatus = 200
            text("Business checking").assertIsOff().performClick()
            clickText("Allow access")
            waitForTextCount("Continue", 2)
            text("Couldn’t send the follow-up.").assertDoesNotExist()
            text("Access expired").assertDoesNotExist()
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
            text("Allow access").assertDoesNotExist()
            reopenActivity { api.readStatus = 200 }
            waitForText("Select accounts")
            text("Allow access").assertDoesNotExist()
        }

    @Test
    fun bankingLinksStayInlineInTablesAndPromoteInProse() = withBankingSession { api, store ->
        val opened = mutableListOf<ConversationLink>()
        val validUrl = bankingBlock.originalUrl
        val crossThreadUrl = validUrl.replace(bankingRequest.threadId, BANK_ACCOUNT)
        val source =
            """
            | Valid | Invalid |
            | --- | --- |
            | [Open bank]($validUrl) | [Other chat]($crossThreadUrl) |

            $validUrl
            """
                .trimIndent()
        renderActionCards(api, store) { cards ->
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                HistoryMarkdown(
                    source = source,
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "table-banking",
                    artifactTurnKey = "table-banking",
                    links =
                        ConversationLinkActions(
                            open = { link, _ -> opened += link },
                            restoreKey = null,
                            restored = {},
                        ),
                    actionContext = ConversationActionContext(bankingRequest.threadId),
                )
            }
        }
        waitForText("Select accounts")
        assertEquals(
            1,
            compose.onAllNodes(hasTestTag("banking-action-card")).fetchSemanticsNodes().size,
        )
        assertEquals(
            0,
            compose
                .onAllNodes(hasTestTag("conversation_unavailable_action_card"))
                .fetchSemanticsNodes()
                .size,
        )
        compose.onNodeWithText("Open bank").assertIsDisplayed().performFirstLinkClick()
        assertEquals(1, opened.size)
        assertTrue(opened.single() is ConversationLink.Web)
        compose.onNodeWithText("Other chat").assertIsDisplayed()
        assertEquals(
            0,
            compose
                .onNodeWithText("Other chat")
                .fetchSemanticsNode()
                .config
                .getOrElse(SemanticsProperties.Text, ::emptyList)
                .sumOf { text -> text.getLinkAnnotations(0, text.length).size },
        )
    }

    @Test
    fun savedSelectionClearsStaleDraftAndReturnsToSummary() =
        withBankingSession({ it.addSecondAccount("Second checking") }) { api, store ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes)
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
            api.status =
                api.status.copy(
                    grant =
                        api.status.grant!!.copy(
                            accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT),
                        ),
                )
            emitChange(changes)
            waitForText("Accounts with access: 2")
            clickText("Change")
            text("Second checking").assertIsOn().performClick()
            text("Second checking").assertIsOff()
            clickText("Allow access")
            waitForTextCount("Continue", 2)
            compose.onAllNodesWithText("Accounts with access: 1").onLast().assertIsDisplayed()
            text("Allow access").assertDoesNotExist()
            text("Change").assertIsDisplayed()
            text("Check status").assertDoesNotExist()
        }

    @Test
    fun failedChangePreservesSelectionDraftUntilConfirmedSave() =
        withBankingSession({
            it.status = bankingStatusFixture(granted = true)
            it.addSecondAccount("Second checking")
        }) { api, store ->
            render(api, store)
            openManage()
            clickText("Change")
            text("Second checking").assertIsOff().performClick()
            text("Second checking").assertIsOn()
            api.mutationStatus = 400
            val allowAccess = text("Allow access")
            allowAccess.performClick()
            val failureInSheet =
                compose.onNode(
                    hasText("Couldn’t update access. Your selection is kept.") and inSheet,
                )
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
    fun sheetRepairReportsBrowserUnavailableThroughOverlayHostCallback() =
        withBankingSession({
            it.status = bankingStatusFixture(granted = true, repair = true)
            it.connectUrl = "https://credential@connect.finicity.com/fixture"
        }) { api, store ->
            val visible = mutableStateOf(true)
            val reported = CopyOnWriteArrayList<String>()
            renderActionCards(api, store) { cards ->
                CompositionLocalProvider(
                    LocalLifecycleOwner provides compose.activity,
                    LocalConversationActionCards provides cards,
                ) {
                    ConversationCardOverlayHost(cards, onBrowserUnavailable = { reported += it })
                    if (visible.value) BankingActionCard(bankingBlock, "message")
                }
            }
            openManage()
            waitForText("Repair")
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
            clickText("Repair")
            waitForText("Couldn’t start bank connection. Try again.")
            compose.waitUntil(5_000) { reported == listOf(bankingRequest.threadId) }
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }

    @Test
    fun settledSummarySheetUsesCloseUntilEditingRestoresCancel() =
        withBankingSession({ it.status = bankingStatusFixture(granted = true) }) { api, store ->
            render(api, store)
            waitForText("Continue")
            clickText("Continue")
            waitForText("Follow-up sent")
            clickText("Manage")
            compose.waitUntilAtLeastOneExists(hasText("Change") and inSheet, 5_000)
            compose.onNode(hasText("Close") and inSheet).assertIsDisplayed()
            compose.onNode(hasText("Cancel") and inSheet).assertDoesNotExist()

            compose.onNode(hasText("Change") and inSheet).performClick()
            compose.onNode(hasText("Allow access") and inSheet).assertIsDisplayed()
            compose.onNode(hasText("Cancel") and inSheet).assertIsDisplayed()
            compose.onNode(hasText("Close") and inSheet).assertDoesNotExist()
            compose.onNode(hasText("Cancel") and inSheet).performClick()
            waitForTextCount("Allow access", 0)
        }

    @Test
    fun revokeShowsProgressAndInlineContinueRetainsKeyboardFocus() = withTouchModeDisabled {
        compose.activityRule.scenario.recreate()
        withHeldWriteSession({ it.status = bankingStatusFixture(granted = true) }) {
            api,
            store,
            gate ->
            render(api, store)
            openManage()
            val sheetRevoke = hasText("Revoke") and inSheet
            requestFocus(sheetRevoke)
            compose.onNode(sheetRevoke).performClick()
            compose.onAllNodesWithText("Revoke").onLast().performClick()
            gate.awaitEntered()
            compose.waitUntilAtLeastOneExists(
                hasText("Revoking banking access…") and inSheet,
                5_000,
            )
            compose
                .onNode(hasText("Revoking banking access…") and hasClickAction() and inSheet)
                .assertIsNotEnabled()
                .assertIsFocused()
        }

        compose.activityRule.scenario.recreate()
        withHeldSession(
            configure = { api, gate ->
                api.status = bankingStatusFixture(granted = true)
                api.composer.beforeSendReturn = gate::block
            },
        ) { api, store, gate ->
            render(api, store)
            waitForText("Continue")
            requestFocus("Continue")
            clickText("Continue")
            gate.awaitEntered()
            waitForText("Sending…")
            text("Sending…").assertIsNotEnabled().assertIsFocused()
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
        val repairButton = hasText("Repair") and hasClickAction() and inSheet
        val connectButton = hasText("Connect bank") and hasClickAction() and inSheet
        val connectingButton = hasText("Starting bank connection…") and hasClickAction() and inSheet

        fun verifyPendingSheetAction(
            trigger: SemanticsMatcher,
            other: SemanticsMatcher,
            pendingWait: SemanticsMatcher,
            pendingFocused: SemanticsMatcher,
            assertSinglePendingStatus: Boolean = false,
        ) {
            compose.activityRule.scenario.recreate()
            withHeldWriteSession({ it.status = repairOnlyStatus }) { api, store, gate ->
                render(api, store)
                openSelectAccounts()
                compose.waitUntilAtLeastOneExists(trigger, 5_000)
                requestFocus(trigger)
                compose.onNode(trigger).performClick()
                gate.awaitEntered()
                compose.waitUntilAtLeastOneExists(pendingWait, 5_000)
                compose.onNode(pendingFocused).assertIsNotEnabled().assertIsFocused()
                if (assertSinglePendingStatus) {
                    assertEquals(
                        1,
                        compose
                            .onAllNodes(hasText("Starting bank connection…") and inSheet)
                            .fetchSemanticsNodes()
                            .size,
                    )
                }
                compose.onNode(other).assertIsNotEnabled().assert(isNotFocusable())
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
            assertSinglePendingStatus = true,
        )
    }
}
