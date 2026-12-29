package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.auth.*
import ai.okou.android.instructions.PersonalInstructions
import ai.okou.android.instructions.PersonalInstructionsService
import ai.okou.android.state.SettingsDestination
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = SettingsFeedbackApplication::class,
)
internal class SettingsReturnFocusTest : ActivityComposeFixture() {
    private val modeCombinations =
        listOf(
            InputMode.Keyboard to InputMode.Keyboard,
            InputMode.Keyboard to InputMode.Touch,
            InputMode.Touch to InputMode.Keyboard,
            InputMode.Touch to InputMode.Touch,
        )

    private val app: SettingsFeedbackApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun closeTransport() {
        val application = app
        application.fixtureReady.countDown()
        application.transport.use { compose.activityRule.scenario.close() }
    }

    private fun createSessionModel(store: ViewModelStore): SessionModel {
        val application = app
        return store.testModel {
            SessionModel(
                    authentication = application.authentication,
                    factory = WorkspaceSessionFactory(application::createWorkspaceSession),
                    apiOrigin = BuildConfig.API_ORIGIN,
                    chatCache = application.chatCache,
                    instructionsDrafts = application.instructionsDrafts,
                    composerJournal = application.composerJournal,
                    runControlOwners = application.runControlOwners,
                    preferencesCache = application.memberPreferencesCache,
                    projectExpansionStore = application.projectExpansionStore,
                    defaultModelStore = application.defaultModelStore,
                    updatesRequired = MutableStateFlow(false),
                    settingsCache = null,
                    searchRecents = application.searchRecents,
                    incomingShares = application.incomingShares,
                    connectorAuthorizationReturns = application.connectorAuthorizationReturns,
                    pushRegistrar = application.pushRegistrar,
                    pushForeground = application.pushForeground,
                    notificationTaps = application.notificationTaps,
                    notificationReconciler = application.notificationReconciler,
                    appEntries = application.appEntries,
                    homeScreenSync = application.homeScreenSync,
                    authenticatedWebProfileStore = application.authenticatedWebProfileStore,
                )
                .also { it.foregroundChanged(true) }
        }
    }

    private fun withSettingsSession(
        includeExternalEditor: Boolean = false,
        block:
            (
                focus: () -> FocusManager,
                setMode: (InputMode) -> Unit,
                currentSession: () -> SessionModel,
                replaceSession: () -> Unit,
            ) -> Unit,
    ) {
        val stores = mutableListOf<ViewModelStore>()
        fun newSession(): SessionModel {
            val store = ViewModelStore()
            stores += store
            return compose.runOnUiThread { createSessionModel(store) }
        }
        try {
            val restoration = StateRestorationTester(compose)
            var mode by mutableStateOf(InputMode.Keyboard)
            app.transport.interceptCommandPath("/api/v2/models") {
                SETTINGS_MODEL_CATALOG.toJsonResponse()
            }
            var activeSession = newSession()
            lateinit var focus: FocusManager
            val input = testInputModeManager({ mode })
            restoration.setContent {
                focus = LocalFocusManager.current
                val session = remember { activeSession }
                val sessionState by session.uiState.collectAsStateWithLifecycle()
                val account by session.account.collectAsStateWithLifecycle(initialValue = null)
                val presentedGeneration = sessionState.generation
                CompositionLocalProvider(LocalInputModeManager provides input) {
                    OkouTheme(dark = false) {
                        val root: @Composable () -> Unit = {
                            SessionRoot(
                                state = sessionState,
                                retry = { session.retry(presentedGeneration) },
                                chooseWorkspace = { id ->
                                    session.chooseWorkspace(id, presentedGeneration)
                                },
                                signOut = { session.signOut(presentedGeneration) },
                                acceptInvitation = { id ->
                                    session.acceptInvitation(id, presentedGeneration)
                                },
                                createWorkspace = { session.createWorkspace(presentedGeneration) },
                                refreshWorkspaceChooser = {
                                    session.refreshWorkspaceChooser(presentedGeneration)
                                },
                                account = account,
                            )
                        }
                        if (includeExternalEditor) {
                            Column(Modifier.fillMaxSize()) {
                                val draftState = rememberTextFieldState("Draft note")
                                OkouOutlinedTextField(
                                    state = draftState,
                                    label = "Draft",
                                    modifier = Modifier.fillMaxWidth().testTag("external_editor"),
                                )
                                Box(Modifier.weight(1f).fillMaxWidth()) { root() }
                            }
                        } else {
                            root()
                        }
                    }
                }
            }
            app.fixtureReady.signalAndAwait { waitDesc("Settings", 5_000) }
            waitIdle("Workspace ready before entering Settings") {
                activeSession.uiState.value.ready != null
            }
            compose.openChatListSettings()
            awaitLabel("Account and security", 5_000)
            val ready = checkNotNull(activeSession.uiState.value.ready)
            waitMainIdle("Settings overview reads settle") {
                ready.settings.defaultModel.state.value.let {
                    it.options != null && it.record != null
                } && ready.settings.uiState.value.conversationOptions.value != null
            }
            compose.waitForIdle()
            block(
                { focus },
                { mode = it },
                { activeSession },
                {
                    val replacement = newSession()
                    waitIdle("Replacement session ready") {
                        replacement.uiState.value.ready != null
                    }
                    assertEquals(
                        activeSession.uiState.value.generation,
                        replacement.uiState.value.generation,
                    )
                    activeSession = replacement
                    restoration.emulateSavedInstanceStateRestore()
                },
            )
        } finally {
            compose.runOnUiThread { stores.forEach(ViewModelStore::clear) }
        }
    }

    private fun activateRow(
        focus: () -> FocusManager,
        openMode: InputMode,
        setMode: (InputMode) -> Unit,
        row: SemanticsNodeInteraction,
    ) {
        onIdle {
            focus().clearFocus(force = true)
            setMode(openMode)
        }
        row.performScrollTo()
        if (openMode == InputMode.Keyboard) {
            row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        } else {
            row.assertIsNotFocused().performClick()
        }
    }

    private fun assertReturnFocus(
        rowLabel: String,
        returnMode: InputMode,
        setMode: (InputMode) -> Unit,
    ) {
        val row = text(rowLabel)
        if (returnMode == InputMode.Keyboard) {
            waitExists(hasText(rowLabel) and isFocused(), 5_000)
        } else {
            compose.waitForIdle()
            row.assertIsNotFocused()
            onIdle { setMode(InputMode.Keyboard) }
            row.assertIsNotFocused()
        }
    }

    @Test
    @KeyboardInput
    fun settingsChildPagesCoverAllInputModesAndPreserveReadingPosition() {
        app.instructionsService =
            object : PersonalInstructionsService {
                override suspend fun personalInstructions() =
                    PersonalInstructions("org-a", "user-a", "", CHAT_DATE, "v1")

                override suspend fun updatePersonalInstructions(
                    content: String,
                    ifVersion: String,
                ) = PersonalInstructions("org-a", "user-a", content, CHAT_DATE, "v2")
            }
        withSettingsSession { focus, setMode, _, _ ->
            // Open source licenses sits below the fold and exercises scroll preservation.
            val licenses = text("Open source licenses").performScrollTo()
            val licensesBounds = licenses.assertIsDisplayed().bounds()
            for ((openMode, returnMode) in modeCombinations) {
                activateRow(focus, openMode, setMode, licenses)
                waitMainIdle { hasAny(hasContentDescription("Search licenses")) }
                onIdle { setMode(returnMode) }
                clickBack()
                waitGone(hasContentDescription("Search licenses"), 5_000)
                assertEquals(licensesBounds, licenses.assertIsDisplayed().bounds())
                assertReturnFocus("Open source licenses", returnMode, setMode)
            }

            // Account and security returns to itself without targeting Email updates.
            val account = text("Account and security").performScrollTo()
            val accountBounds = account.assertIsDisplayed().bounds()
            for ((openMode, returnMode) in modeCombinations) {
                activateRow(focus, openMode, setMode, account)
                awaitLabel("Close profile", 5_000)
                onIdle { setMode(returnMode) }
                text("Close profile").performClick()
                waitGone(hasText("Close profile"), 5_000)
                assertEquals(accountBounds, account.assertIsDisplayed().bounds())
                assertReturnFocus("Account and security", returnMode, setMode)
                text("Email updates").assertIsNotFocused()
            }

            // Personal instructions overlay over Overview follows the same return rule.
            val instructions = text("Personal instructions").performScrollTo()
            val instructionsBounds = instructions.assertIsDisplayed().bounds()
            for ((openMode, returnMode) in modeCombinations) {
                activateRow(focus, openMode, setMode, instructions)
                waitTag("instructions_editor", 5_000)
                onIdle { setMode(returnMode) }
                text("Cancel").performClick()
                waitGone(hasTestTag("personal_instructions"), 5_000)
                assertEquals(instructionsBounds, instructions.assertIsDisplayed().bounds())
                assertReturnFocus("Personal instructions", returnMode, setMode)
            }
        }
    }

    @Test
    @KeyboardInput
    fun emailHelpProfileReturnCoversAllInputModesAndStaysDistinctFromAccountRow() {
        app.settings.email.delivery = "no-email"
        withSettingsSession { focus, setMode, _, _ ->
            val email = text("Email updates").performScrollTo()
            val emailBounds = email.assertIsDisplayed().bounds()
            for ((openMode, returnMode) in modeCombinations) {
                activateRow(focus, openMode, setMode, email)
                awaitLabel("Check your account email", 5_000).performClick()
                awaitLabel("Close profile", 5_000)
                onIdle { setMode(returnMode) }
                text("Close profile").performClick()
                waitGone(hasText("Close profile"), 5_000)
                assertEquals(emailBounds, email.assertIsDisplayed().bounds())
                assertReturnFocus("Email updates", returnMode, setMode)
                text("Account and security").assertIsNotFocused()
            }

            // Direct Email updates sheet dismissal also uses input mode on return.
            for ((openMode, returnMode) in
                listOf(
                    InputMode.Touch to InputMode.Keyboard,
                    InputMode.Keyboard to InputMode.Touch,
                )) {
                activateRow(focus, openMode, setMode, email)
                awaitLabel("Check your account email", 5_000)
                onIdle { setMode(returnMode) }
                pressDialogBack()
                waitGone(hasText("Check your account email"), 5_000)
                assertEquals(emailBounds, email.assertIsDisplayed().bounds())
                assertReturnFocus("Email updates", returnMode, setMode)
            }
        }
    }

    @Test
    @KeyboardInput
    fun settingsOverviewSignOutCancelCoversAllInputModesAndConfirmRetires() {
        withSettingsSession { focus, setMode, _, _ ->
            val signOut = text("Sign out").performScrollTo()
            val signOutBounds = signOut.assertIsDisplayed().bounds()
            for ((openMode, returnMode) in modeCombinations) {
                activateRow(focus, openMode, setMode, signOut)
                awaitLabel("Sign out of Okou?", 5_000)
                onIdle { setMode(returnMode) }
                text("Cancel").performClick()
                waitGone(hasText("Sign out of Okou?"), 5_000)
                assertEquals(signOutBounds, signOut.assertIsDisplayed().bounds())
                assertReturnFocus("Sign out", returnMode, setMode)
            }

            val auth = app.authentication as TestAuthentication
            onIdle { auth.signOutAction = { error("Sign-out failed") } }
            activateRow(focus, InputMode.Touch, setMode, signOut)
            awaitLabel("Sign out of Okou?", 5_000)
            onIdle { setMode(InputMode.Keyboard) }
            node(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
            waitGone(hasText("Sign out of Okou?"), 5_000)
            awaitLabel(app.getString(R.string.auth_sign_out_failed), 5_000)
            text("Sign out").performScrollTo().assertIsNotFocused()
        }
    }

    @Test
    @KeyboardInput
    fun delayedMemberBalancesReadinessUsesInputModeOnArrival() {
        app.workspaceRole = OrganizationRole.ADMIN
        (app.authentication as TestAuthentication).available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:admin"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        val usagePackGate = AtomicReference<LatchGate?>(null)
        app.transport.interceptCommand { request ->
            if (request.requestUrl?.encodedPath == "/api/billing/usage-pack-credits") {
                val active = usagePackGate.get()
                if (active != null) active.hold(10)
            }
            null
        }
        withSettingsSession { focus, setMode, _, replaceSession ->
            text("Credit balance").scrollAndClick()
            awaitLabel("Member balances", 5_000)

            for ((openMode, returnMode) in
                listOf(
                    InputMode.Touch to InputMode.Keyboard,
                    InputMode.Keyboard to InputMode.Touch,
                )) {
                val memberBalances = text("Member balances")
                activateRow(focus, openMode, setMode, memberBalances)
                awaitMatch(hasText("Alex Chen", substring = true), 5_000)

                val gate = LatchGate()
                usagePackGate.set(gate)
                try {
                    releaseLatches(gate.release) {
                        replaceSession()
                        waitMainIdle("Credit balance waits on usage pack read") {
                            gate.started.count == 0L
                        }
                        clickBack()
                        awaitLabel("Credit balance", 5_000)
                        waitGone(hasText("Member balances"), 5_000)
                        onIdle { setMode(returnMode) }
                        gate.release.countDown()
                        awaitLabel("Member balances", 5_000)
                        assertReturnFocus("Member balances", returnMode, setMode)
                    }
                } finally {
                    usagePackGate.set(null)
                }
            }
        }
    }

    @Test
    @KeyboardInput
    fun restoredFeatureSwitchesLoadsCatalogAfterDebugAccessIsConfirmed() {
        withRestoredFeatureSwitches(listOf("_debug")) {
            awaitLabel("futureFeature", 5_000)
            desc("Search feature switches").assertIsEnabled()
            text("Maintainer: All maintainers").assertIsEnabled()
            assertEquals(2, app.settings.labReads.get())
        }
    }

    @Test
    @KeyboardInput
    fun restoredFeatureSwitchesReturnsToAccountWhenDebugAccessIsRevoked() {
        withRestoredFeatureSwitches(emptyList()) {
            waitExists(hasText("Account and security") and isFocused(), 5_000)
            assertMissing("Developer options", "Feature switches")
            assertEquals(1, app.settings.labReads.get())
        }
    }

    private fun withRestoredFeatureSwitches(enabled: List<String>, verify: () -> Unit) {
        val settings = app.settings
        settings.enabledFeatureSwitches = listOf("_debug")
        withSettingsSession { focus, setMode, _, replaceSession ->
            val enabledReads = settings.featureSwitchReads.get()
            activateRow(focus, InputMode.Keyboard, setMode, awaitLabel("Developer options", 5_000))
            activateRow(focus, InputMode.Keyboard, setMode, awaitLabel("Feature switches", 5_000))
            awaitLabel("futureFeature", 5_000)
            assertEquals(enabledReads, settings.featureSwitchReads.get())
            assertEquals(1, settings.labReads.get())

            val gate = LatchGate()
            app.transport.interceptCommandPath("/api/feature-switches/enabled") {
                gate.hold(10)
                null
            }
            releaseLatches(gate.release) {
                replaceSession()
                waitMainIdle("Restored Feature switches checks debug access", 5_000) {
                    gate.started.count == 0L
                }
                assertDisplayedWithout("Feature switches", "futureFeature")
                desc("Search feature switches").assertIsDisplayed().assertIsNotEnabled()
                text("Maintainer: All maintainers").assertIsDisplayed().assertIsNotEnabled()
                advance(ContentReadFeedbackDelayMillis + 48)
                tag("feature-switches-skeleton").assertIsDisplayed()
                assertEquals(1, settings.labReads.get())
                settings.enabledFeatureSwitches = enabled
            }
            verify()
            tag("feature-switches-skeleton").assertDoesNotExist()
            assertEquals(enabledReads + 1, settings.featureSwitchReads.get())
        }
    }

    @Test
    @KeyboardInput
    fun delayedDeveloperOptionsRetiresOnDeliberateFocusAndUnavailableOrigin() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val switchGate = AtomicReference<LatchGate?>(null)
        app.transport.interceptCommand { request ->
            if (request.requestUrl?.encodedPath == "/api/feature-switches/enabled") {
                val active = switchGate.get()
                if (active != null) active.hold(10)
            }
            null
        }
        withSettingsSession { focus, setMode, currentSession, replaceSession ->
            awaitLabel("Developer options", 5_000)
            activateRow(focus, InputMode.Touch, setMode, text("Developer options"))
            awaitLabel("Feature switches", 5_000)

            val gate = LatchGate()
            switchGate.set(gate)
            try {
                releaseLatches(gate.release) {
                    replaceSession()
                    waitMainIdle("Developer options waits on feature switch read") {
                        gate.started.count == 0L
                    }
                    clickBack()
                    awaitLabel("Account and security", 5_000)
                    waitGone(hasText("Developer options"), 5_000)

                    // Deliberately focusing another control while waiting retires the return.
                    onIdle { setMode(InputMode.Keyboard) }
                    val signOut = text("Sign out").performScrollTo()
                    signOut.focus(assertSuccess = false).assertIsFocused()

                    gate.release.countDown()
                    awaitLabel("Developer options", 5_000)
                    signOut.assertIsFocused()
                    text("Developer options").assertIsNotFocused()
                }
            } finally {
                switchGate.set(null)
            }

            // Revoking Developer options in Touch mode leaves fallback Account unfocused.
            val developer = text("Developer options")
            activateRow(focus, InputMode.Keyboard, setMode, developer)
            awaitLabel("Feature switches", 5_000)
            onIdle { setMode(InputMode.Touch) }
            app.settings.enabledFeatureSwitches = emptyList()
            val model = checkNotNull(currentSession().uiState.value.ready).settings
            onIdle {
                model.visible(null)
                model.visible(SettingsDestination.DeveloperOptions)
            }
            waitMainIdle("Revoked debug switch refreshes to disabled") {
                model.uiState.value.conversationOptions.value?.debug == false
            }
            awaitLabel("Account and security", 5_000)
            waitGone(hasText("Developer options"), 5_000)
            assertReturnFocus("Account and security", InputMode.Touch, setMode)
        }
    }

    @Test
    @KeyboardInput
    fun restoredDeveloperOptionsWaitsForAccessAndReturnsToAccountOnRevocation() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        withSettingsSession { focus, setMode, _, replaceSession ->
            activateRow(focus, InputMode.Keyboard, setMode, awaitLabel("Developer options", 5_000))
            awaitLabel("Feature switches", 5_000)

            val loading = desc("Refreshing feature switches")
            fun checkPending() {
                assertDisplayedWithout("Developer options", "Build commit", "Feature switches")
                loading.assertIsDisplayed().assertHasNoClickAction()
            }
            restoreWithPendingAccess(replaceSession, pending = ::checkPending)
            awaitLabel("Feature switches", 5_000).assertIsEnabled()
            loading.assertDoesNotExist()

            app.settings.enabledFeatureSwitches = emptyList()
            restoreWithPendingAccess(replaceSession, pending = ::checkPending)
            waitExists(hasText("Account and security") and isFocused(), 5_000)
            assertMissing("Developer options", "Feature switches")
            loading.assertDoesNotExist()
        }
    }

    @Test
    @KeyboardInput
    fun restoredModelUsageKeepsLoadingUntilDataArrivesAndReturnsToSubscriptionsOnCheckFailure() {
        app.settings.enabledFeatureSwitches = listOf("usageSubscriptionTokens")
        withSettingsSession { focus, setMode, _, replaceSession ->
            activateRow(focus, InputMode.Keyboard, setMode, awaitLabel("Model usage", 5_000))
            awaitLabel("170K", 5_000)

            val loading = desc("Refreshing model usage")
            fun checkPending() {
                assertDisplayedWithout("Model usage", "170K", "Total tokens")
                text("Today").assertIsDisplayed().assertIsNotEnabled()
                loading.assertIsDisplayed().assertHasNoClickAction()
            }
            val usage = LatchGate()
            app.transport.interceptCommandPath("/api/usage/subscription-tokens") {
                usage.hold(10)
                null
            }
            releaseLatches(usage.release) {
                restoreWithPendingAccess(replaceSession) {
                    checkPending()
                    assertEquals(1L, usage.started.count)
                }
                waitMainIdle("Granted access starts the usage read", 5_000) {
                    usage.started.count == 0L
                }
                text("Today").assertIsEnabled()
                loading.assertIsDisplayed()
            }
            awaitLabel("170K", 5_000)
            loading.assertDoesNotExist()

            val reads = app.settings.modelUsageReads.size
            restoreWithPendingAccess(replaceSession, failCheck = true, pending = ::checkPending)
            waitExists(hasText("Subscriptions") and isFocused(), 5_000)
            assertMissing("Model usage", "170K")
            loading.assertDoesNotExist()
            assertEquals(reads, app.settings.modelUsageReads.size)
        }
    }

    private fun restoreWithPendingAccess(
        replaceSession: () -> Unit,
        failCheck: Boolean = false,
        pending: () -> Unit,
    ) {
        val gate = LatchGate()
        app.transport.interceptCommandPath("/api/feature-switches/enabled") {
            gate.hold(10)
            if (failCheck) errorResponse("BAD_REQUEST", "Unavailable", 400) else null
        }
        releaseLatches(gate.release) {
            replaceSession()
            waitMainIdle("Restored Settings page checks access", 5_000) { gate.started.count == 0L }
            desc("Back").assertIsDisplayed().assertIsEnabled()
            advance(ContentReadFeedbackDelayMillis + 48)
            pending()
        }
    }

    @Test
    @KeyboardInput
    fun staleSettingsReturnRetiresOnRouteExitAndAccountChange() {
        withSettingsSession { focus, setMode, _, _ ->
            // Opening a chat from Credit usage leaves Settings and retires the pending return.
            activateRow(focus, InputMode.Touch, setMode, text("Credit usage"))
            awaitMatch(hasText("Quarterly forecast", substring = true), 5_000)
            partialText("Quarterly forecast").scrollAndClick()
            awaitLabel("Open chat", 5_000).performClick()
            waitDesc("Chat actions", 5_000)
            node(hasText("Personal chat") and !inTag("chat_list")).assertIsDisplayed()
            clickBack()
            waitDesc("Settings", 5_000)
            onIdle { setMode(InputMode.Keyboard) }
            compose.openChatListSettings()
            awaitLabel("Credit usage", 5_000)
            text("Credit usage").assertIsNotFocused()

            // Switching accounts inside Profile retires the workspace and its pending return.
            activateRow(focus, InputMode.Touch, setMode, text("Account and security"))
            awaitLabel("Close profile", 5_000)
            onIdle {
                val auth = app.authentication as TestAuthentication
                auth.state.value = testAuthenticationState("user-b", "session-b", workspace = null)
            }
            awaitLabel("Choose a workspace", 5_000)
            onIdle { setMode(InputMode.Keyboard) }
            assertMissing("Close profile", "Account and security")
        }
    }

    @Test
    @KeyboardInput
    fun touchSettingsReturnPreservesExternalEditorFocusAndSelection() {
        app.settings.email.delivery = "no-email"
        withSettingsSession(includeExternalEditor = true) { _, setMode, _, _ ->
            onIdle { setMode(InputMode.Touch) }
            val editor = tag("external_editor")
            editor.performClick().assertIsFocused()
            editor.performTextInputSelection(TextRange(2, 7))
            assertEquals(TextRange(2, 7), editor.selectionRange())

            text("Account and security").scrollAndClick()
            awaitLabel("Close profile", 5_000).performClick()
            waitGone(hasText("Close profile"), 5_000)
            text("Account and security").assertIsNotFocused()
            editor.assertIsFocused()
            assertEquals(TextRange(2, 7), editor.selectionRange())

            text("Email updates").scrollAndClick()
            awaitLabel("Check your account email", 5_000).performClick()
            awaitLabel("Close profile", 5_000).performClick()
            waitGone(hasText("Close profile"), 5_000)
            text("Email updates").assertIsNotFocused()
            editor.assertIsFocused()
            assertEquals(TextRange(2, 7), editor.selectionRange())
            onIdle { setMode(InputMode.Keyboard) }
            text("Email updates").assertIsNotFocused()
        }
    }

    private companion object {
        const val SETTINGS_MODEL_CATALOG =
            """{"preference":{"selectedModel":null,"serviceTier":null,"modelSettings":{},"selectedImageModel":null},"models":[{"id":"auto","name":"Okou","shortName":"Okou","provider":"built-in"},{"id":"gpt-test","name":"GPT Test","shortName":"GPT Test","provider":"codex"}]}"""
    }
}
