package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.BankingWorkspaceStatusGrantStatus
import ai.okou.android.api.generated.SaveBankingGrantRequest
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.resolvePalette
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
import androidx.test.platform.app.InstrumentationRegistry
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
    fun liveAccountReorderingKeepsKeyboardFocusWithTheAccountIdentity() = withNonTouchMode {
        withBankingSession { api, store ->
            api.addSecondAccount("Second checking")
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes)
            waitForText("Select accounts")
            compose.onNodeWithText("Select accounts").performClick()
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
                compose.onNodeWithText("Second checking").fetchSemanticsNode().boundsInRoot.top <
                    compose
                        .onNodeWithText("Business checking")
                        .fetchSemanticsNode()
                        .boundsInRoot
                        .top
            }
            compose.onNodeWithText("Second checking").assertIsFocused()
        }
    }

    @Test
    fun openAccountReviewReturnsToSelectionWhenTheGrantExpiresElsewhere() =
        withBankingSession({ it.status = bankingStatusFixture(granted = true) }) { api, store ->
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            render(api, store, changes)
            waitForText("Manage")
            compose.onNodeWithText("Manage").performClick()
            compose.onNodeWithText("Revoke").assertIsDisplayed().performClick()
            compose.onNodeWithText("Revoke banking access?").assertIsDisplayed()
            api.status =
                api.status.copy(
                    grant =
                        api.status.grant!!.copy(status = BankingWorkspaceStatusGrantStatus.EXPIRED),
                )
            emitChange(changes)
            waitForText("Access expired")
            compose.onNodeWithText("Revoke banking access?").assertDoesNotExist()
            api.status = api.status.copy(session = bankingStatusFixture(pending = true).session)
            emitChange(changes)
            waitForText("Waiting for bank connection…")
            api.status = api.status.copy(session = null)
            emitChange(changes)
            waitForText("Access expired")
            compose.onNodeWithText("Allow access").assertIsNotEnabled()
            compose.onNodeWithText("Business checking").assertIsOff().performClick()
            compose.onNodeWithText("Allow access").performClick()
            waitForText("Accounts with access: 1")
            compose.onNodeWithText("Revoke banking access?").assertDoesNotExist()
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
            waitForText("Manage")
            compose.onNodeWithText("Manage").performClick()
            compose.onNodeWithText("Change").assertIsEnabled().performSemanticsAction(
                SemanticsActions.OnClick,
            ) {
                clock.reachDeadline()
                assertTrue(it())
            }
            waitForText("Access expired")
            compose.onNodeWithText("Business checking").assertIsOff()
            compose.onNodeWithText("Allow access").assertIsNotEnabled()
            compose.onNodeWithText("Savings").assertIsOff().performClick()
            compose.onNodeWithText("Allow access").performClick()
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
            waitForText("Manage")
            compose.onNodeWithText("Manage").performClick()
            compose.onNodeWithText("Revoke").performClick()
            compose.onNodeWithText("Revoke banking access?").assertIsDisplayed()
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
            compose.onNodeWithText("Revoke banking access?").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertDoesNotExist()
            compose.onNodeWithText("Allow access").assertIsNotEnabled()
            compose.onNodeWithText("Business checking").assertIsOff()
            assertEquals(newer, api.status.grant)
            assertTrue(api.requests.none { it.method == "POST" })
        }
    }

    @Test
    fun revokeConfirmationSurvivesSheetRecreation() =
        withBankingSession({ it.status = bankingStatusFixture(granted = true) }) { api, store ->
            val showOverlay = mutableStateOf(true)
            render(api, store, showOverlay = { showOverlay.value })
            waitForText("Manage")
            compose.onNodeWithText("Manage").performClick()
            compose.onNodeWithText("Revoke").assertIsDisplayed().performClick()
            compose.onNodeWithText("Revoke banking access?").assertIsDisplayed()

            // Recreate the overlay host against the same ViewModelStore.
            compose.runOnIdle { showOverlay.value = false }
            compose.waitForIdle()
            compose.onNodeWithText("Revoke banking access?").assertDoesNotExist()
            compose.runOnIdle { showOverlay.value = true }
            compose.waitForIdle()
            compose.onNodeWithText("Revoke banking access?").assertIsDisplayed()

            compose.onAllNodesWithText("Revoke").onLast().performClick()
            waitForText("Allow access")
            assertTrue(api.requests.any { it.path == "/api/banking/workspace/grant/revoke" })
        }

    @Test
    fun connectBankIsolatesPendingFocusAndSwapToTriggeringCard() =
        withNonTouchMode(recreate = true) {
            val connectEntered = CountDownLatch(1)
            val releaseConnect = CountDownLatch(1)
            withBankingSession({ api ->
                api.status = bankingStatusFixture(connected = false)
                api.beforeWrite = {
                    connectEntered.countDown()
                    assertTrue(releaseConnect.await(5, TimeUnit.SECONDS))
                }
            }) { api, store ->
                try {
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

                    compose.onNode(card1Connect).performSemanticsAction(
                        SemanticsActions.RequestFocus,
                    ) {
                        assertTrue(it())
                    }
                    compose.onNode(card1Connect).assertIsFocused().performClick()
                    assertTrue(connectEntered.await(5, TimeUnit.SECONDS))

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
                } finally {
                    releaseConnect.countDown()
                }
            }
        }
}

abstract class BankingActionCardFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
                compose.runOnIdle { store.clear() }
            }
        }
    }

    internal fun withNonTouchMode(recreate: Boolean = false, block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            if (recreate) compose.activityRule.scenario.recreate()
            block()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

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

    internal fun requestFocus(text: String) {
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.RequestFocus) {
            assertTrue(it())
        }
        compose.onNodeWithText(text).assertIsFocused()
    }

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
            compose.onNodeWithText("Connect bank").performClick()
            waitForText("Waiting for bank connection…")
            compose.onNodeWithText("Connect bank").assertIsEnabled()
            compose.onNodeWithText("Select accounts").assertDoesNotExist()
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
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            api.readStatus = 400
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            waitForText("Couldn’t load banking access.")
            compose.onNodeWithText("Connect bank").assertIsEnabled()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            api.readStatus = 200
            api.connectUrl = "https://credential@connect.finicity.com/fixture"
            compose.onNodeWithText("Connect bank").performClick()
            waitForText("Couldn’t start bank connection. Try again.")
            assertEquals(1, unavailable.get())
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }

    @Test
    fun pendingBankReadLeavesTheNativeCardVisible() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        withBankingSession({ api ->
            api.beforeRead = {
                entered.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
            }
        }) { api, store ->
            try {
                render(api, store)
                compose.waitUntil(5_000) { entered.count == 0L }
                compose.onNodeWithTag("banking-action-card").assertIsDisplayed()
                compose.onNodeWithText("Personal banking access").assertIsDisplayed()
                compose.onNodeWithText(BANK_REASON).assertIsDisplayed()
                release.countDown()
                waitForText("Select accounts")
                compose.onNodeWithText("Select accounts").assertIsEnabled()
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun accountSelectionDurationAndExplicitContinueUseTheRealTransport() {
        val enteredSave = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        withBankingSession({ api ->
            api.beforeWrite = {
                enteredSave.countDown()
                assertTrue(releaseSave.await(10, TimeUnit.SECONDS))
            }
        }) { api, store ->
            try {
                val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val visible = mutableStateOf(true)
                render(api, store, changes, showCard = { visible.value })
                waitForText("Select accounts")
                compose.onNodeWithText("Select accounts").performClick()
                compose.onNodeWithText("Business checking").assertIsOff()
                compose.onNodeWithText("7 days").performClick()
                compose.onNodeWithText("24 hours").performClick()
                compose.runOnIdle { visible.value = false }
                compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
                api.addSecondAccount("Savings")
                emitChange(changes)
                waitForText("Savings")
                compose.onNodeWithText("Savings").assertIsOff()
                compose.onNodeWithText("Allow access").assertIsNotEnabled()
                compose.onNodeWithText("Business checking").assertIsOff().performClick()
                compose.onNodeWithText("Savings").performClick()
                compose.onNodeWithText("Savings").assertIsOn()
                clickBeforeNextFrame("Savings", "Allow access")
                compose.waitUntil(5_000) { enteredSave.count == 0L }
                compose.onNodeWithText("Saving…").assertIsNotEnabled()
                compose.onNodeWithText("Cancel").assertIsNotEnabled()
                releaseSave.countDown()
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
            } finally {
                releaseSave.countDown()
            }
        }
    }

    private fun clickBeforeNextFrame(vararg labels: String) {
        val clicks = labels.map { label ->
            val node =
                compose
                    .onNodeWithText(label)
                    .assertIsDisplayed()
                    .assertIsEnabled()
                    .fetchSemanticsNode()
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
            waitForText("Manage")
            compose.onNodeWithText("Manage").performClick()
            compose.onNodeWithText("Change").performClick()
            compose.onNodeWithText("Business checking").assertIsOn()
            compose.onNodeWithText("7 days").performClick()
            compose.onNodeWithText("1 hour").performClick()

            val repaired =
                bankingStatusFixture().connection!!.copy(accounts = listOf(checking, savings))
            api.status = initial.copy(connection = repaired, grant = grant)
            emitChange(changes)
            waitForText("Savings")
            compose.onNodeWithText("Savings").assertIsOff().performClick()
            api.status =
                initial.copy(
                    connection = repaired.copy(accounts = listOf(savings)),
                    grant = null,
                )
            emitChange(changes)
            compose.waitUntilDoesNotExist(hasText("Business checking"), 5_000)
            compose.onNodeWithText("Savings").assertIsOn()

            api.status = initial.copy(connection = repaired, grant = grant)
            emitChange(changes)
            waitForText("Business checking")
            compose.onNodeWithText("Business checking").assertIsOff()
            compose.onNodeWithText("Savings").assertIsOn()
            compose.onNodeWithText("Allow access").performClick()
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
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            compose
                .onNodeWithText("Bank connection needs repair.", useUnmergedTree = true)
                .assertTextColor(colors.error)
            compose.onNodeWithText("Manage").performClick()
            compose.onNodeWithText("Other Bank").assertIsDisplayed()
            compose.onNodeWithText("Change").performClick()
            compose.onNodeWithText("Business checking").assertIsOn()
            compose.onNodeWithText("Revoke").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Revoke banking access?").assertIsDisplayed()
            assertTrue(api.requests.none { it.path?.endsWith("/revoke") == true })
            compose.onAllNodesWithText("Revoke").onLast().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Revoke").fetchSemanticsNodes().isEmpty() &&
                    compose.onNodeWithText("Allow access").isDisplayed()
            }
            assertEquals(BankingWorkspaceStatusGrantStatus.REVOKED, api.status.grant?.status)
            compose.onNodeWithText("Business checking").assertIsDisplayed().assertIsOff()
            compose.onNodeWithText("Allow access").assertIsNotEnabled()
            compose.onNodeWithText("Savings").assertDoesNotExist()

            val repaired = api.status.connection!!.accounts.map { it.copy(repairRequired = false) }
            api.status =
                api.status.copy(
                    connection = bankingStatusFixture().connection!!.copy(accounts = repaired),
                )
            emitChange(changes)
            waitForText("Savings")
            compose.onNodeWithText("Savings").assertIsOff().performClick()
            compose.onNodeWithText("Allow access").performClick()
            waitForText("Change")
            assertEquals(listOf(BANK_REPAIR_ACCOUNT), api.savedGrant().accountIds)
            assertTrue(api.composer.inputs.isEmpty())
        }

    @Test
    fun loadFailureRecoversWithoutManualRetryAndDisabledBankingBecomesUnavailable() =
        withBankingSession({ it.readStatus = 400 }) { api, store ->
            render(api, store)
            waitForText("Couldn’t load banking access.")
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            compose
                .onNodeWithText("Couldn’t load banking access.", useUnmergedTree = true)
                .assertTextColor(colors.onSurfaceVariant)
            compose.onNodeWithText("Try again").assertDoesNotExist()
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            api.readStatus = 403
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            waitForText("Action unavailable")
            compose.onNodeWithTag("conversation_unavailable_action_card").assertIsDisplayed()
        }

    @Test
    fun dismissingAccountReviewReturnsKeyboardFocusToOriginatingAction() =
        withNonTouchMode(recreate = true) {
            withBankingSession { api, store ->
                render(api, store)
                waitForText("Select accounts")
                requestFocus("Select accounts")
                compose.onNodeWithText("Select accounts").performKeyInput { pressKey(Key.Enter) }
                waitForText("Allow access")
                compose.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
                waitForTextCount("Allow access", 0)
                compose.onNodeWithText("Select accounts").assertIsFocused()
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
            val inSheet = hasAnyAncestor(isDialog())
            render(api, store)
            waitForText("Select accounts")
            compose.onNode(activeCount).assertDoesNotExist()
            compose.onNode(expires).assertDoesNotExist()
            compose.onNodeWithText("Select accounts").performClick()
            compose.onNodeWithText("Allow access").assertIsNotEnabled()
            compose.onNodeWithText("Business checking").assertIsOff().performClick()
            compose.onNode(activeCount and inSheet).assertDoesNotExist()
            compose.onNode(expires and inSheet).assertDoesNotExist()

            compose.onNodeWithText("Allow access").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Continue") and inSheet, 5_000)
            val polite =
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            compose.onNode(activeCount and inSheet).assertIsDisplayed().assert(polite)
            compose.onNode(expires and inSheet).assertIsDisplayed().assert(polite)
            compose.onNodeWithText("Cancel").performClick()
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
            compose.onNodeWithText("Accounts with access: 1").assertIsDisplayed()
            compose.onNodeWithText("Continue").performClick()
            waitForText("Follow-up sent")
            compose.onNodeWithText("Manage").assertIsDisplayed()
            compose.onNodeWithText("Select accounts").assertDoesNotExist()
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
            compose.onNodeWithText("Continue").performClick()
            waitForText("Couldn’t send the follow-up.")
            compose.onNodeWithText("Continue").assertIsEnabled()
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Manage").performClick()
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
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertDoesNotExist()
            compose.onNodeWithText("Revoke").assertIsEnabled()
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
            assertTrue(api.requests.all { it.method == "GET" })
        }

    @Test
    fun failedFollowupRemainsRetryableInSheetAndFailedRevokeStaysOnSummary() =
        withBankingSession({ it.status = bankingStatusFixture(granted = true) }) { api, store ->
            val originalHandler = api.composer.chats.commandResponse
            api.failFollowupWithUnavailable()
            render(api, store)
            waitForText("Manage")
            compose.onNodeWithText("Manage").performClick()
            waitForText("Revoke")
            api.mutationStatus = 400
            compose.onNodeWithText("Revoke").performClick()
            compose.onAllNodesWithText("Revoke").onLast().performClick()
            waitForText("Couldn’t revoke banking access. Try again.")
            waitForTextCount("Continue", 2)
            compose.onNodeWithText("Allow access").assertDoesNotExist()
            compose.onNodeWithText("Change").assertIsDisplayed()

            compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
            waitForText("Couldn’t send the follow-up.")
            compose.onNodeWithText("Check status").assertDoesNotExist()
            waitForTextCount("Continue", 2)
            api.composer.chats.commandResponse = originalHandler
            compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
            waitForTextCount("Follow-up sent", 2)
            compose.onNodeWithText("Continue").assertDoesNotExist()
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
            compose.onNodeWithText("Continue").performClick()
            waitForText("Couldn’t send the follow-up.")
            compose.onNodeWithText("Manage").performClick()
            waitForText("Revoke")

            api.mutationStatus = 400
            compose.onNodeWithText("Revoke").performClick()
            compose.onAllNodesWithText("Revoke").onLast().performClick()
            waitForTextCount("Couldn’t revoke banking access. Try again.", 2)
            compose.onNodeWithText("Couldn’t send the follow-up.").assertDoesNotExist()

            compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
            waitForTextCount("Couldn’t send the follow-up.", 2)

            api.status =
                api.status.copy(
                    grant =
                        api.status.grant!!.copy(status = BankingWorkspaceStatusGrantStatus.EXPIRED),
                )
            emitChange(changes)
            waitForTextCount("Access expired", 2)
            compose.onNodeWithText("Couldn’t send the follow-up.").assertDoesNotExist()

            api.mutationStatus = 200
            compose.onNodeWithText("Business checking").assertIsOff().performClick()
            compose.onNodeWithText("Allow access").performClick()
            waitForTextCount("Continue", 2)
            compose.onNodeWithText("Couldn’t send the follow-up.").assertDoesNotExist()
            compose.onNodeWithText("Access expired").assertDoesNotExist()
        }

    @Test
    fun disablingBankingClosesOpenReviewSheetWithoutReopeningOnRecovery() =
        withBankingSession { api, store ->
            render(api, store)
            waitForText("Select accounts")
            compose.onNodeWithText("Select accounts").performClick()
            waitForText("Allow access")
            api.mutationStatus = 403
            compose.onNodeWithText("Business checking").performClick()
            compose.onNodeWithText("Allow access").performClick()
            waitForText("Action unavailable")
            compose.onNodeWithText("Allow access").assertDoesNotExist()
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            api.readStatus = 200
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            waitForText("Select accounts")
            compose.onNodeWithText("Allow access").assertDoesNotExist()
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
            waitForText("Select accounts")
            compose.onNodeWithText("Select accounts").performClick()
            compose.onNodeWithText("Second checking").assertIsOff().performClick()
            compose.onNodeWithText("Second checking").assertIsOn()
            clickBeforeNextFrame("Second checking", "Business checking")
            compose.onNodeWithText("Business checking").assertIsOn()
            compose.onNodeWithText("Second checking").assertIsOff()
            clickBeforeNextFrame("Business checking", "Allow access")
            compose.onNodeWithText("Allow access").assertIsNotEnabled()
            compose.onNodeWithText("Business checking").assertIsOff().performClick()
            compose.onNodeWithText("Allow access").performClick()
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
            compose.onNodeWithText("Change").performClick()
            compose.onNodeWithText("Second checking").assertIsOn()
            compose.onNodeWithText("Second checking").performClick()
            compose.onNodeWithText("Second checking").assertIsOff()
            compose.onNodeWithText("Allow access").performClick()
            waitForTextCount("Continue", 2)
            compose.onAllNodesWithText("Accounts with access: 1").onLast().assertIsDisplayed()
            compose.onNodeWithText("Allow access").assertDoesNotExist()
            compose.onNodeWithText("Change").assertIsDisplayed()
            compose.onNodeWithText("Check status").assertDoesNotExist()
        }

    @Test
    fun failedChangePreservesSelectionDraftUntilConfirmedSave() =
        withBankingSession({
            it.status = bankingStatusFixture(granted = true)
            it.addSecondAccount("Second checking")
        }) { api, store ->
            render(api, store)
            waitForText("Manage")
            compose.onNodeWithText("Manage").performClick()
            compose.onNodeWithText("Change").performClick()
            compose.onNodeWithText("Second checking").assertIsOff().performClick()
            compose.onNodeWithText("Second checking").assertIsOn()
            api.mutationStatus = 400
            val allowAccess = compose.onNodeWithText("Allow access")
            allowAccess.performClick()
            val failureInSheet =
                compose.onNode(
                    hasText("Couldn’t update access. Your selection is kept.") and
                        hasAnyAncestor(isDialog()),
                )
            // The error can appear while the status read still keeps the save action busy.
            compose.waitUntil("the error and retry action are visible in the sheet", 5_000) {
                failureInSheet.isDisplayed() && allowAccess.isDisplayed()
            }
            allowAccess.assertIsEnabled()
            compose.onNodeWithText("Second checking").assertIsOn()
            api.mutationStatus = 200
            allowAccess.performClick()
            waitForTextCount("Accounts with access: 2", 2)
            allowAccess.assertDoesNotExist()
            compose.onNodeWithText("Change").assertIsDisplayed()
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
            waitForText("Manage")
            compose.onNodeWithText("Manage").performClick()
            waitForText("Repair")
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
            compose.onNodeWithText("Repair").performClick()
            waitForText("Couldn’t start bank connection. Try again.")
            compose.waitUntil(5_000) { reported == listOf(bankingRequest.threadId) }
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }

    @Test
    fun settledSummarySheetUsesCloseUntilEditingRestoresCancel() =
        withBankingSession({ it.status = bankingStatusFixture(granted = true) }) { api, store ->
            val inSheet = hasAnyAncestor(isDialog())
            render(api, store)
            waitForText("Continue")
            compose.onNodeWithText("Continue").performClick()
            waitForText("Follow-up sent")
            compose.onNodeWithText("Manage").performClick()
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
    fun connectAndRevokeShowProgressAndInlineContinueRetainsKeyboardFocus() = withNonTouchMode {
        compose.activityRule.scenario.recreate()
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        withBankingSession({ api ->
            api.status = bankingStatusFixture(connected = false)
            api.beforeWrite = {
                connectEntered.countDown()
                assertTrue(releaseConnect.await(5, TimeUnit.SECONDS))
            }
        }) { api, store ->
            try {
                render(api, store)
                waitForText("Connect bank")
                requestFocus("Connect bank")
                val connect = compose.onNodeWithText("Connect bank")
                connect.performClick()
                assertTrue(connectEntered.await(5, TimeUnit.SECONDS))
                waitForText("Starting bank connection…")
                compose
                    .onNode(hasText("Starting bank connection…") and hasClickAction())
                    .assertIsNotEnabled()
                    .assertIsFocused()
            } finally {
                releaseConnect.countDown()
            }
        }

        compose.activityRule.scenario.recreate()
        val revokeEntered = CountDownLatch(1)
        val releaseRevoke = CountDownLatch(1)
        withBankingSession({ api ->
            api.status = bankingStatusFixture(granted = true)
            api.beforeWrite = {
                revokeEntered.countDown()
                assertTrue(releaseRevoke.await(5, TimeUnit.SECONDS))
            }
        }) { api, store ->
            val inSheet = hasAnyAncestor(isDialog())
            try {
                render(api, store)
                waitForText("Manage")
                compose.onNodeWithText("Manage").performClick()
                val sheetRevoke = hasText("Revoke") and inSheet
                compose.onNode(sheetRevoke).performSemanticsAction(SemanticsActions.RequestFocus) {
                    assertTrue(it())
                }
                compose.onNode(sheetRevoke).assertIsFocused().performClick()
                compose.onAllNodesWithText("Revoke").onLast().performClick()
                assertTrue(revokeEntered.await(5, TimeUnit.SECONDS))
                compose.waitUntilAtLeastOneExists(
                    hasText("Revoking banking access…") and inSheet,
                    5_000,
                )
                compose
                    .onNode(hasText("Revoking banking access…") and hasClickAction() and inSheet)
                    .assertIsNotEnabled()
                    .assertIsFocused()
            } finally {
                releaseRevoke.countDown()
            }
        }

        compose.activityRule.scenario.recreate()
        val sendEntered = CountDownLatch(1)
        val releaseSend = CountDownLatch(1)
        withBankingSession({ api ->
            api.status = bankingStatusFixture(granted = true)
            api.composer.beforeSendReturn = {
                sendEntered.countDown()
                assertTrue(releaseSend.await(5, TimeUnit.SECONDS))
            }
        }) { api, store ->
            try {
                render(api, store)
                waitForText("Continue")
                requestFocus("Continue")
                compose.onNodeWithText("Continue").performClick()
                assertTrue(sendEntered.await(5, TimeUnit.SECONDS))
                waitForText("Sending…")
                compose.onNodeWithText("Sending…").assertIsNotEnabled().assertIsFocused()
            } finally {
                releaseSend.countDown()
            }
        }
    }

    @Test
    fun sheetRepairAndConnectIsolatePendingFocusAndProgress() = withNonTouchMode {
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

        compose.activityRule.scenario.recreate()
        val repairEntered = CountDownLatch(1)
        val releaseRepair = CountDownLatch(1)
        withBankingSession({ api ->
            api.status = repairOnlyStatus
            api.beforeWrite = {
                repairEntered.countDown()
                assertTrue(releaseRepair.await(5, TimeUnit.SECONDS))
            }
        }) { api, store ->
            val inSheet = hasAnyAncestor(isDialog())
            try {
                render(api, store)
                waitForText("Select accounts")
                compose.onNodeWithText("Select accounts").performClick()
                val repairButton = hasText("Repair") and hasClickAction() and inSheet
                val connectButton = hasText("Connect bank") and hasClickAction() and inSheet
                compose.waitUntilAtLeastOneExists(repairButton, 5_000)
                compose.onNode(repairButton).performSemanticsAction(SemanticsActions.RequestFocus) {
                    assertTrue(it())
                }
                compose.onNode(repairButton).assertIsFocused().performClick()
                assertTrue(repairEntered.await(5, TimeUnit.SECONDS))

                compose.waitUntilAtLeastOneExists(
                    hasText("Starting bank connection…") and inSheet,
                    5_000,
                )
                compose.onNode(repairButton).assertIsNotEnabled().assertIsFocused()
                compose.onNode(connectButton).assertIsNotEnabled().assert(isNotFocusable())
            } finally {
                releaseRepair.countDown()
            }
        }

        compose.activityRule.scenario.recreate()
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        withBankingSession({ api ->
            api.status = repairOnlyStatus
            api.beforeWrite = {
                connectEntered.countDown()
                assertTrue(releaseConnect.await(5, TimeUnit.SECONDS))
            }
        }) { api, store ->
            val inSheet = hasAnyAncestor(isDialog())
            try {
                render(api, store)
                waitForText("Select accounts")
                compose.onNodeWithText("Select accounts").performClick()
                val repairButton = hasText("Repair") and hasClickAction() and inSheet
                val connectButton = hasText("Connect bank") and hasClickAction() and inSheet
                compose.waitUntilAtLeastOneExists(connectButton, 5_000)
                compose.onNode(connectButton).performSemanticsAction(
                    SemanticsActions.RequestFocus,
                ) {
                    assertTrue(it())
                }
                compose.onNode(connectButton).assertIsFocused().performClick()
                assertTrue(connectEntered.await(5, TimeUnit.SECONDS))

                val connectingButton =
                    hasText("Starting bank connection…") and hasClickAction() and inSheet
                compose.waitUntilAtLeastOneExists(connectingButton, 5_000)
                compose.onNode(connectingButton).assertIsNotEnabled().assertIsFocused()
                assertEquals(
                    1,
                    compose
                        .onAllNodes(hasText("Starting bank connection…") and inSheet)
                        .fetchSemanticsNodes()
                        .size,
                )
                compose.onNode(repairButton).assertIsNotEnabled().assert(isNotFocusable())
            } finally {
                releaseConnect.countDown()
            }
        }
    }
}
