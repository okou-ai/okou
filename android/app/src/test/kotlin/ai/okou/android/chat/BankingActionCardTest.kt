package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.BankingWorkspaceStatusGrantStatus
import ai.okou.android.api.generated.SaveBankingGrantRequest
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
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
    fun liveAccountReorderingKeepsKeyboardFocusWithTheAccountIdentity() {
        val instrumentation =
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        BankingApiFixture().use { api ->
            val initial = api.status.connection!!
            api.status =
                api.status.copy(
                    connection =
                        initial.copy(
                            accounts =
                                initial.accounts +
                                    initial.accounts
                                        .first()
                                        .copy(id = BANK_REPAIR_ACCOUNT, name = "Second checking"),
                        ),
                )
            val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val store = ViewModelStore()
            try {
                render(api, store, changes)
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                compose.onNodeWithText("Select accounts").performClick()
                compose.waitForIdle()
                compose.onNodeWithText("Second checking").performSemanticsAction(
                    SemanticsActions.RequestFocus,
                ) {
                    assertTrue(it())
                }
                compose.onNodeWithText("Second checking").assertIsFocused()
                api.status =
                    api.status.copy(
                        connection =
                            api.status.connection!!.copy(
                                accounts = api.status.connection!!.accounts.reversed(),
                            ),
                    )
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntil(5_000) {
                    compose
                        .onNodeWithText("Second checking")
                        .fetchSemanticsNode()
                        .boundsInRoot
                        .top <
                        compose
                            .onNodeWithText("Business checking")
                            .fetchSemanticsNode()
                            .boundsInRoot
                            .top
                }
                compose.onNodeWithText("Second checking").assertIsFocused()
            } finally {
                try {
                    compose.runOnIdle { store.clear() }
                } finally {
                    instrumentation.resetInTouchMode()
                }
            }
        }
    }

    @Test
    fun openAccountReviewReturnsToSelectionWhenTheGrantExpiresElsewhere() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(granted = true)
            val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val store = ViewModelStore()
            try {
                render(api, store, changes)
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
                compose.onNodeWithText("Manage").performClick()
                compose.onNodeWithText("Revoke").assertIsDisplayed().performClick()
                compose.onNodeWithText("Revoke banking access?").assertIsDisplayed()
                api.status =
                    api.status.copy(
                        grant =
                            api.status.grant!!.copy(
                                status = BankingWorkspaceStatusGrantStatus.EXPIRED,
                            ),
                    )
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilAtLeastOneExists(hasText("Access expired"), 5_000)
                compose.onNodeWithText("Revoke banking access?").assertDoesNotExist()
                api.status = api.status.copy(session = bankingStatusFixture(pending = true).session)
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilAtLeastOneExists(hasText("Waiting for bank connection…"), 5_000)
                api.status = api.status.copy(session = null)
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilAtLeastOneExists(hasText("Access expired"), 5_000)
                compose.onNodeWithText("Allow access").assertIsNotEnabled()
                compose.onNodeWithText("Business checking").assertIsOff().performClick()
                compose.onNodeWithText("Allow access").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Accounts with access: 1"), 5_000)
                compose.onNodeWithText("Revoke banking access?").assertDoesNotExist()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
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
        BankingApiFixture().use { api ->
            val clock = GrantClock()
            api.status = clock.checkingGrant()
            val store = ViewModelStore()
            try {
                render(api, store, clock = clock)
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
                compose.onNodeWithText("Manage").performClick()
                compose.onNodeWithText("Change").assertIsEnabled().performSemanticsAction(
                    SemanticsActions.OnClick,
                ) {
                    clock.reachDeadline()
                    assertTrue(it())
                }
                compose.waitUntilAtLeastOneExists(hasText("Access expired"), 5_000)
                compose.onNodeWithText("Business checking").assertIsOff()
                compose.onNodeWithText("Allow access").assertIsNotEnabled()
                compose.onNodeWithText("Savings").assertIsOff().performClick()
                compose.onNodeWithText("Allow access").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Change"), 5_000)
                assertEquals(listOf(BANK_REPAIR_ACCOUNT), api.savedGrant().accountIds)
                assertTrue(api.composer.inputs.isEmpty())
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun deadlineClosesRevokeAndRejectsConfirmation() {
        BankingApiFixture().use { api ->
            val clock = GrantClock()
            val initial = bankingStatusFixture(granted = true)
            val grant = checkNotNull(initial.grant)
            val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            api.status = initial.copy(grant = grant.copy(expiresAt = clock.expiresAt))
            val store = ViewModelStore()
            try {
                render(api, store, changes, clock = clock)
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
                compose.onNodeWithText("Manage").performClick()
                compose.onNodeWithText("Revoke").performClick()
                compose.onNodeWithText("Revoke banking access?").assertIsDisplayed()
                // The server has replaced the grant. Confirm at the deadline.
                val newer = grant.copy(purpose = "Review tax records")
                api.status = initial.copy(grant = newer)
                compose
                    .onAllNodesWithText("Revoke")
                    .onLast()
                    .assertIsEnabled()
                    .performSemanticsAction(SemanticsActions.OnClick) {
                        clock.reachDeadline()
                        assertTrue(it())
                    }
                compose.waitUntilAtLeastOneExists(hasText("Access expired"), 5_000)
                compose.onNodeWithText("Revoke banking access?").assertDoesNotExist()
                compose.onNodeWithText("Continue").assertDoesNotExist()
                compose.onNodeWithText("Allow access").assertIsNotEnabled()
                compose.onNodeWithText("Business checking").assertIsOff()
                assertEquals(newer, api.status.grant)
                assertTrue(api.requests.none { it.method == "POST" })
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun revokeConfirmationSurvivesSheetRecreation() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(granted = true)
            val store = ViewModelStore()
            val showOverlay = androidx.compose.runtime.mutableStateOf(true)
            try {
                render(api, store, showOverlay = { showOverlay.value })
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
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
                compose.waitUntilAtLeastOneExists(hasText("Allow access"), 5_000)
                assertTrue(api.requests.any { it.path == "/api/banking/workspace/grant/revoke" })
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }
}

abstract class BankingActionCardFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    internal fun render(
        api: BankingApiFixture,
        store: ViewModelStore,
        changes: kotlinx.coroutines.flow.Flow<Unit> = emptyFlow(),
        clock: Clock = Clock.System,
        lifecycleOwner: LifecycleOwner = compose.activity,
        history: StateFlow<ConversationUiState>? = null,
        onModel: (BankingActionModel) -> Unit = {},
        showCard: () -> Boolean = { true },
        showOverlay: () -> Boolean = { true },
        unavailable: () -> Unit = {},
    ) {
        val owner =
            object : ViewModelStoreOwner {
                override val viewModelStore = store
            }
        compose.setContent {
            val cards =
                androidx.lifecycle.viewmodel.compose.viewModel(viewModelStoreOwner = owner) {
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
            OkouTheme(dark = false) {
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
    fun connectLaunchesOnceAndUnsafeProviderUrlsUseTheConversationFeedback() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(connected = false)
            val store = ViewModelStore()
            val unavailable = AtomicInteger()
            try {
                render(api, store) { unavailable.incrementAndGet() }
                compose.waitUntilAtLeastOneExists(hasText("Connect bank"), 5_000)
                compose.onNodeWithText("Connect bank").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Waiting for bank connection…"), 5_000)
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
                compose.waitUntilAtLeastOneExists(hasText("Couldn’t load banking access."), 5_000)
                compose.onNodeWithText("Connect bank").assertIsEnabled()
                assertNull(shadowOf(compose.activity).nextStartedActivity)
                api.readStatus = 200
                api.connectUrl = "https://credential@connect.finicity.com/fixture"
                compose.onNodeWithText("Connect bank").performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t start bank connection. Try again."),
                    5_000,
                )
                assertEquals(1, unavailable.get())
                assertNull(shadowOf(compose.activity).nextStartedActivity)
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun pendingBankReadLeavesTheNativeCardVisible() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BankingApiFixture().use { api ->
            api.beforeRead = {
                entered.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
            }
            val store = ViewModelStore()
            try {
                render(api, store)
                compose.waitUntil(5_000) { entered.count == 0L }
                compose.onNodeWithTag("banking-action-card").assertIsDisplayed()
                compose.onNodeWithText("Personal banking access").assertIsDisplayed()
                compose.onNodeWithText(BANK_REASON).assertIsDisplayed()
                release.countDown()
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                compose.onNodeWithText("Select accounts").assertIsEnabled()
            } finally {
                release.countDown()
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun accountSelectionDurationAndExplicitContinueUseTheRealTransport() {
        val enteredSave = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        BankingApiFixture().use { api ->
            api.beforeWrite = {
                enteredSave.countDown()
                assertTrue(releaseSave.await(10, TimeUnit.SECONDS))
            }
            val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val store = ViewModelStore()
            try {
                val visible = mutableStateOf(true)
                render(api, store, changes, showCard = { visible.value })
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                compose.onNodeWithText("Select accounts").performClick()
                compose.onNodeWithText("Business checking").assertIsOff()
                compose.onNodeWithText("7 days").performClick()
                compose.onNodeWithText("24 hours").performClick()
                compose.runOnIdle { visible.value = false }
                compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
                val connection = api.status.connection!!
                val checking = connection.accounts.single()
                val savings = checking.copy(id = BANK_REPAIR_ACCOUNT, name = "Savings")
                api.status =
                    api.status.copy(
                        connection = connection.copy(accounts = listOf(checking, savings)),
                    )
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilAtLeastOneExists(hasText("Savings"), 5_000)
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
                compose.waitUntilAtLeastOneExists(hasText("Accounts with access: 1"), 5_000)
                assertTrue(api.composer.inputs.isEmpty())
                compose.waitUntilAtLeastOneExists(hasText("Continue"), 5_000)
                compose
                    .onAllNodesWithText("Continue")
                    .onLast()
                    .assertIsEnabled()
                    .assertIsDisplayed()
                    .performClick()
                compose.waitForIdle()
                compose.waitUntilAtLeastOneExists(hasText("Follow-up sent"), 5_000)
                assertTrue(compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isEmpty())
                assertEquals(1, api.composer.inputs.size)
            } finally {
                releaseSave.countDown()
                compose.runOnIdle { store.clear() }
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
    fun changingAccessKeepsOnlyContinuouslyHealthyChoicesAcrossGrantChanges() {
        BankingApiFixture().use { api ->
            val initial = bankingStatusFixture(granted = true, repair = true)
            val connection = initial.connection!!
            val checking = connection.accounts.first()
            val savings = connection.accounts.last().copy(repairRequired = false)
            val grant = initial.grant!!.copy(accountIds = listOf(checking.id, savings.id))
            api.status = initial.copy(grant = grant)
            val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val store = ViewModelStore()
            try {
                render(api, store, changes)
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
                compose.onNodeWithText("Manage").performClick()
                compose.onNodeWithText("Change").performClick()
                compose.onNodeWithText("Business checking").assertIsOn()
                compose.onNodeWithText("7 days").performClick()
                compose.onNodeWithText("1 hour").performClick()

                val repaired =
                    bankingStatusFixture().connection!!.copy(accounts = listOf(checking, savings))
                api.status = initial.copy(connection = repaired, grant = grant)
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilAtLeastOneExists(hasText("Savings"), 5_000)
                compose.onNodeWithText("Savings").assertIsOff().performClick()
                api.status =
                    initial.copy(
                        connection = repaired.copy(accounts = listOf(savings)),
                        grant = null,
                    )
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilDoesNotExist(hasText("Business checking"), 5_000)
                compose.onNodeWithText("Savings").assertIsOn()

                api.status = initial.copy(connection = repaired, grant = grant)
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilAtLeastOneExists(hasText("Business checking"), 5_000)
                compose.onNodeWithText("Business checking").assertIsOff()
                compose.onNodeWithText("Savings").assertIsOn()
                compose.onNodeWithText("Allow access").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Change"), 5_000)
                assertEquals(
                    SaveBankingGrantRequest(
                        listOf(savings.id),
                        SaveBankingGrantRequestDuration.VALUE_1H,
                        BANK_REASON,
                    ),
                    api.savedGrant(),
                )
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun revokeRequiresTheDestructiveConfirmationAndKeepsHealthyAccountsSeparate() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(granted = true, repair = true)
            val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val store = ViewModelStore()
            try {
                render(api, store, changes)
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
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
                assertEquals(
                    BankingWorkspaceStatusGrantStatus.REVOKED,
                    api.status.grant?.status,
                )
                compose.onNodeWithText("Business checking").assertIsDisplayed().assertIsOff()
                compose.onNodeWithText("Allow access").assertIsNotEnabled()
                compose.onNodeWithText("Savings").assertDoesNotExist()

                val repaired =
                    api.status.connection!!.accounts.map { it.copy(repairRequired = false) }
                api.status =
                    api.status.copy(
                        connection = bankingStatusFixture().connection!!.copy(accounts = repaired),
                    )
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilAtLeastOneExists(hasText("Savings"), 5_000)
                compose.onNodeWithText("Savings").assertIsOff().performClick()
                compose.onNodeWithText("Allow access").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Change"), 5_000)
                assertEquals(listOf(BANK_REPAIR_ACCOUNT), api.savedGrant().accountIds)
                assertTrue(api.composer.inputs.isEmpty())
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun loadFailureRecoversWithoutManualRetryAndDisabledBankingBecomesUnavailable() {
        BankingApiFixture().use { api ->
            api.readStatus = 400
            val store = ViewModelStore()
            try {
                render(api, store)
                compose.waitUntilAtLeastOneExists(hasText("Couldn’t load banking access."), 5_000)
                val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
                compose
                    .onNodeWithText("Couldn’t load banking access.", useUnmergedTree = true)
                    .assertTextColor(colors.onSurfaceVariant)
                compose.onNodeWithText("Try again").assertDoesNotExist()
                compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                api.readStatus = 403
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntilAtLeastOneExists(hasText("Action unavailable"), 5_000)
                compose.onNodeWithTag("conversation_unavailable_action_card").assertIsDisplayed()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun dismissingAccountReviewReturnsKeyboardFocusToOriginatingAction() {
        val instrumentation =
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        compose.activityRule.scenario.recreate()
        BankingApiFixture().use { api ->
            val store = ViewModelStore()
            try {
                render(api, store)
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                compose.onNodeWithText("Select accounts").performSemanticsAction(
                    SemanticsActions.RequestFocus,
                ) {
                    assertTrue(it())
                }
                compose.onNodeWithText("Select accounts").assertIsFocused()
                compose.onNodeWithText("Select accounts").performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilAtLeastOneExists(hasText("Allow access"), 5_000)
                compose.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Allow access").fetchSemanticsNodes().isEmpty()
                }
                compose.onNodeWithText("Select accounts").assertIsFocused()
            } finally {
                try {
                    compose.runOnIdle { store.clear() }
                } finally {
                    instrumentation.resetInTouchMode()
                }
            }
        }
    }

    @Test
    fun cardAndSheetShowAccountCountAndExpiryOnlyForTheRequestedPurpose() {
        BankingApiFixture().use { api ->
            val status = bankingStatusFixture(granted = true)
            api.status = status.copy(grant = status.grant!!.copy(purpose = "Review tax records"))
            val store = ViewModelStore()
            val activeCount = hasText("Accounts with access: 1")
            val expires = hasText("Expires ", substring = true)
            val inSheet = hasAnyAncestor(isDialog())
            try {
                render(api, store)
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                compose.onNode(activeCount).assertDoesNotExist()
                compose.onNode(expires).assertDoesNotExist()
                compose.onNodeWithText("Select accounts").performClick()
                compose.onNodeWithText("Allow access").assertIsNotEnabled()
                compose.onNodeWithText("Business checking").assertIsOff().performClick()
                compose.onNode(activeCount and inSheet).assertDoesNotExist()
                compose.onNode(expires and inSheet).assertDoesNotExist()

                compose.onNodeWithText("Allow access").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Continue") and inSheet, 5_000)
                compose.onNode(activeCount and inSheet).assertIsDisplayed()
                compose.onNode(expires and inSheet).assertIsDisplayed()
                compose.onNodeWithText("Cancel").performClick()
                compose.onNode(activeCount).assertIsDisplayed()
                compose.onNode(expires).assertIsDisplayed()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun sentFollowupShowsOnlyManageAndCountsOnlyHealthyGrantedAccounts() {
        BankingApiFixture().use { api ->
            val base = bankingStatusFixture(granted = true, repair = true)
            api.status =
                base.copy(
                    grant =
                        base.grant!!.copy(
                            accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT),
                            expiresAt = "not-an-iso-instant",
                        ),
                )
            val store = ViewModelStore()
            try {
                render(api, store)
                compose.waitUntilAtLeastOneExists(hasText("Continue"), 5_000)
                compose.onNodeWithText("Accounts with access: 1").assertIsDisplayed()
                compose.onNodeWithText("Continue").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Follow-up sent"), 5_000)
                compose.onNodeWithText("Manage").assertIsDisplayed()
                compose.onNodeWithText("Select accounts").assertDoesNotExist()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun transcriptRejectionSettlesFailedSendInCardAndOpenSheet() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(granted = true)
            api.failFollowupWithUnavailable()
            val store = ViewModelStore()
            val history = MutableStateFlow(ConversationUiState())
            val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
            try {
                render(api, store, history = history)
                compose.waitUntilAtLeastOneExists(hasText("Continue"), 5_000)
                compose.onNodeWithText("Continue").performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t send the follow-up."),
                    5_000,
                )
                compose.onNodeWithText("Continue").assertIsEnabled()
                compose.onNodeWithText("Check status").assertDoesNotExist()
                compose.onNodeWithText("Manage").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Revoke"), 5_000)
                compose.runOnIdle {
                    history.value =
                        historyWithInput(
                            bankingRequest.threadId,
                            key.clientEventId,
                            FollowupDelivery.Rejected,
                        )
                }
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Follow-up rejected").fetchSemanticsNodes().size == 2
                }
                compose.onNodeWithText("Check status").assertDoesNotExist()
                compose.onNodeWithText("Continue").assertDoesNotExist()
                compose.onNodeWithText("Revoke").assertIsEnabled()
                assertEquals(1, api.composer.requests.count { it.method == "POST" })
                assertTrue(api.requests.all { it.method == "GET" })
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun failedFollowupRemainsRetryableInSheetAndFailedRevokeStaysOnSummary() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(granted = true)
            val originalHandler = api.composer.chats.commandResponse
            api.failFollowupWithUnavailable()
            val store = ViewModelStore()
            try {
                render(api, store)
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
                compose.onNodeWithText("Manage").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Revoke"), 5_000)
                api.mutationStatus = 400
                compose.onNodeWithText("Revoke").performClick()
                compose.onAllNodesWithText("Revoke").onLast().performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t revoke banking access. Try again."),
                    5_000,
                )
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Continue").fetchSemanticsNodes().size == 2
                }
                compose.onNodeWithText("Allow access").assertDoesNotExist()
                compose.onNodeWithText("Change").assertIsDisplayed()

                compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t send the follow-up."),
                    5_000,
                )
                compose.onNodeWithText("Check status").assertDoesNotExist()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Continue").fetchSemanticsNodes().size == 2
                }
                api.composer.chats.commandResponse = originalHandler
                compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Follow-up sent").fetchSemanticsNodes().size == 2
                }
                compose.onNodeWithText("Continue").assertDoesNotExist()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun failedFollowupDoesNotMaskWriteFailureOrGrantExpiry() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(granted = true)
            api.failFollowupWithUnavailable()
            val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val store = ViewModelStore()
            try {
                render(api, store, changes)
                compose.waitUntilAtLeastOneExists(hasText("Continue"), 5_000)
                compose.onNodeWithText("Continue").performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t send the follow-up."),
                    5_000,
                )
                compose.onNodeWithText("Manage").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Revoke"), 5_000)

                api.mutationStatus = 400
                compose.onNodeWithText("Revoke").performClick()
                compose.onAllNodesWithText("Revoke").onLast().performClick()
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodesWithText("Couldn’t revoke banking access. Try again.")
                        .fetchSemanticsNodes()
                        .size == 2
                }
                compose.onNodeWithText("Couldn’t send the follow-up.").assertDoesNotExist()

                compose.onAllNodesWithText("Continue").onLast().assertIsEnabled().performClick()
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodesWithText("Couldn’t send the follow-up.")
                        .fetchSemanticsNodes()
                        .size == 2
                }

                api.status =
                    api.status.copy(
                        grant =
                            api.status.grant!!.copy(
                                status = BankingWorkspaceStatusGrantStatus.EXPIRED,
                            ),
                    )
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Access expired").fetchSemanticsNodes().size == 2
                }
                compose.onNodeWithText("Couldn’t send the follow-up.").assertDoesNotExist()

                api.mutationStatus = 200
                compose.onNodeWithText("Business checking").assertIsOff().performClick()
                compose.onNodeWithText("Allow access").performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Continue").fetchSemanticsNodes().size == 2
                }
                compose.onNodeWithText("Couldn’t send the follow-up.").assertDoesNotExist()
                compose.onNodeWithText("Access expired").assertDoesNotExist()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun disablingBankingClosesOpenReviewSheetWithoutReopeningOnRecovery() {
        BankingApiFixture().use { api ->
            val store = ViewModelStore()
            try {
                render(api, store)
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                compose.onNodeWithText("Select accounts").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Allow access"), 5_000)
                api.mutationStatus = 403
                compose.onNodeWithText("Business checking").performClick()
                compose.onNodeWithText("Allow access").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Action unavailable"), 5_000)
                compose.onNodeWithText("Allow access").assertDoesNotExist()
                compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                api.readStatus = 200
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                compose.onNodeWithText("Allow access").assertDoesNotExist()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun bankingLinksStayInlineInTablesAndPromoteInProse() {
        BankingApiFixture().use { api ->
            val store = ViewModelStore()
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
            try {
                val owner =
                    object : ViewModelStoreOwner {
                        override val viewModelStore = store
                    }
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting { scope ->
                                ConversationActionCardStores(
                                    bankingActions =
                                        BankingActionModel(
                                            api.service,
                                            api.composer.service,
                                            {},
                                            { throw it },
                                            scope,
                                        ),
                                )
                            }
                        }
                    OkouTheme(dark = false) {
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
                }
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
                assertEquals(
                    1,
                    compose
                        .onAllNodes(hasTestTag("banking-action-card"))
                        .fetchSemanticsNodes()
                        .size,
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
                        .sumOf { text ->
                            text.getLinkAnnotations(0, text.length).size
                        },
                )
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun savedSelectionClearsStaleDraftAndReturnsToSummary() {
        BankingApiFixture().use { api ->
            val initial = api.status.connection!!
            api.status =
                api.status.copy(
                    connection =
                        initial.copy(
                            accounts =
                                initial.accounts +
                                    initial.accounts
                                        .first()
                                        .copy(id = BANK_REPAIR_ACCOUNT, name = "Second checking"),
                        ),
                )
            val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val store = ViewModelStore()
            try {
                render(api, store, changes)
                compose.waitUntilAtLeastOneExists(hasText("Select accounts"), 5_000)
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
                compose.waitUntilAtLeastOneExists(hasText("Accounts with access: 1"), 5_000)
                assertEquals(listOf(BANK_ACCOUNT), api.savedGrant().accountIds)
                api.status =
                    api.status.copy(
                        grant =
                            api.status.grant!!.copy(
                                accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT),
                            ),
                    )
                compose.runOnIdle { assertTrue(changes.tryEmit(Unit)) }
                compose.waitUntilAtLeastOneExists(hasText("Accounts with access: 2"), 5_000)
                compose.onNodeWithText("Change").performClick()
                compose.onNodeWithText("Second checking").assertIsOn()
                compose.onNodeWithText("Second checking").performClick()
                compose.onNodeWithText("Second checking").assertIsOff()
                compose.onNodeWithText("Allow access").performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Continue").fetchSemanticsNodes().size == 2
                }
                compose.onAllNodesWithText("Accounts with access: 1").onLast().assertIsDisplayed()
                compose.onNodeWithText("Allow access").assertDoesNotExist()
                compose.onNodeWithText("Change").assertIsDisplayed()
                compose.onNodeWithText("Check status").assertDoesNotExist()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun failedChangePreservesSelectionDraftUntilConfirmedSave() {
        BankingApiFixture().use { api ->
            val base = bankingStatusFixture(granted = true)
            val connection = base.connection!!
            val second = connection.accounts.first()
            val extra = second.copy(id = BANK_REPAIR_ACCOUNT, name = "Second checking")
            api.status =
                base.copy(connection = connection.copy(accounts = connection.accounts + extra))
            val store = ViewModelStore()
            try {
                render(api, store)
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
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
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodesWithText("Accounts with access: 2")
                        .fetchSemanticsNodes()
                        .size == 2
                }
                allowAccess.assertDoesNotExist()
                compose.onNodeWithText("Change").assertIsDisplayed()
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun sheetRepairReportsBrowserUnavailableThroughOverlayHostCallback() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(granted = true, repair = true)
            api.connectUrl = "https://credential@connect.finicity.com/fixture"
            val store = ViewModelStore()
            val owner =
                object : ViewModelStoreOwner {
                    override val viewModelStore = store
                }
            val visible = mutableStateOf(true)
            val reported = CopyOnWriteArrayList<String>()
            try {
                compose.setContent {
                    val cards =
                        androidx.lifecycle.viewmodel.compose.viewModel(
                            viewModelStoreOwner = owner,
                        ) {
                            ConversationActionCards.forTesting { scope ->
                                ConversationActionCardStores(
                                    bankingActions =
                                        BankingActionModel(
                                            api.service,
                                            api.composer.service,
                                            {},
                                            { throw it },
                                            scope,
                                        ),
                                )
                            }
                        }
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalLifecycleOwner provides compose.activity,
                            LocalConversationActionCards provides cards,
                        ) {
                            ConversationCardOverlayHost(
                                cards,
                                onBrowserUnavailable = { reported += it },
                            )
                            if (visible.value) BankingActionCard(bankingBlock, "message")
                        }
                    }
                }
                compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
                compose.onNodeWithText("Manage").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Repair"), 5_000)
                compose.runOnIdle { visible.value = false }
                compose.onNodeWithTag("banking-action-card").assertDoesNotExist()
                compose.onNodeWithText("Repair").performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t start bank connection. Try again."),
                    5_000,
                )
                compose.waitUntil(5_000) { reported == listOf(bankingRequest.threadId) }
                assertNull(shadowOf(compose.activity).nextStartedActivity)
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun settledSummarySheetUsesCloseUntilEditingRestoresCancel() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(granted = true)
            val store = ViewModelStore()
            val inSheet = hasAnyAncestor(isDialog())
            try {
                render(api, store)
                compose.waitUntilAtLeastOneExists(hasText("Continue"), 5_000)
                compose.onNodeWithText("Continue").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Follow-up sent"), 5_000)
                compose.onNodeWithText("Manage").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Change") and inSheet, 5_000)
                compose.onNode(hasText("Close") and inSheet).assertIsDisplayed()
                compose.onNode(hasText("Cancel") and inSheet).assertDoesNotExist()

                compose.onNode(hasText("Change") and inSheet).performClick()
                compose.onNode(hasText("Allow access") and inSheet).assertIsDisplayed()
                compose.onNode(hasText("Cancel") and inSheet).assertIsDisplayed()
                compose.onNode(hasText("Close") and inSheet).assertDoesNotExist()
                compose.onNode(hasText("Cancel") and inSheet).performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("Allow access").fetchSemanticsNodes().isEmpty()
                }
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun connectAndRevokeShowProgressAndInlineContinueRetainsKeyboardFocus() {
        val instrumentation =
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            BankingApiFixture().use { api ->
                val connectEntered = CountDownLatch(1)
                val releaseConnect = CountDownLatch(1)
                api.status = bankingStatusFixture(connected = false)
                api.beforeWrite = {
                    connectEntered.countDown()
                    assertTrue(releaseConnect.await(5, TimeUnit.SECONDS))
                }
                val store = ViewModelStore()
                try {
                    render(api, store)
                    compose.waitUntilAtLeastOneExists(hasText("Connect bank"), 5_000)
                    val connect = compose.onNodeWithText("Connect bank")
                    connect.performSemanticsAction(SemanticsActions.RequestFocus) {
                        assertTrue(it())
                    }
                    connect.assertIsFocused().performClick()
                    assertTrue(connectEntered.await(5, TimeUnit.SECONDS))
                    compose.waitUntilAtLeastOneExists(hasText("Starting bank connection…"), 5_000)
                    connect.assertIsNotEnabled().assertIsFocused()
                } finally {
                    releaseConnect.countDown()
                    compose.runOnIdle { store.clear() }
                }
            }

            compose.activityRule.scenario.recreate()
            BankingApiFixture().use { api ->
                val revokeEntered = CountDownLatch(1)
                val releaseRevoke = CountDownLatch(1)
                api.status = bankingStatusFixture(granted = true)
                api.beforeWrite = {
                    revokeEntered.countDown()
                    assertTrue(releaseRevoke.await(5, TimeUnit.SECONDS))
                }
                val store = ViewModelStore()
                val inSheet = hasAnyAncestor(isDialog())
                try {
                    render(api, store)
                    compose.waitUntilAtLeastOneExists(hasText("Manage"), 5_000)
                    compose.onNodeWithText("Manage").performClick()
                    compose.onNode(hasText("Revoke") and inSheet).performClick()
                    compose.onAllNodesWithText("Revoke").onLast().performClick()
                    assertTrue(revokeEntered.await(5, TimeUnit.SECONDS))
                    compose.waitUntilAtLeastOneExists(
                        hasText("Revoking banking access…") and inSheet,
                        5_000,
                    )
                } finally {
                    releaseRevoke.countDown()
                    compose.runOnIdle { store.clear() }
                }
            }

            compose.activityRule.scenario.recreate()
            BankingApiFixture().use { api ->
                val sendEntered = CountDownLatch(1)
                val releaseSend = CountDownLatch(1)
                api.status = bankingStatusFixture(granted = true)
                api.composer.beforeSendReturn = {
                    sendEntered.countDown()
                    assertTrue(releaseSend.await(5, TimeUnit.SECONDS))
                }
                val store = ViewModelStore()
                try {
                    render(api, store)
                    compose.waitUntilAtLeastOneExists(hasText("Continue"), 5_000)
                    val continueButton = compose.onNodeWithText("Continue")
                    continueButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                        assertTrue(it())
                    }
                    continueButton.assertIsFocused().performClick()
                    assertTrue(sendEntered.await(5, TimeUnit.SECONDS))
                    compose.waitUntilAtLeastOneExists(hasText("Sending…"), 5_000)
                    compose.onNodeWithText("Sending…").assertIsNotEnabled().assertIsFocused()
                } finally {
                    releaseSend.countDown()
                    compose.runOnIdle { store.clear() }
                }
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
