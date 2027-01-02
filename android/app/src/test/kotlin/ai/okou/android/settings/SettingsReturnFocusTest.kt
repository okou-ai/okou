package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.auth.*
import ai.okou.android.feature.workspaceselection.R as SelectionR
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        pushDiagnostics: (@Composable ColumnScope.() -> Unit)? = null,
        windowFocused: (() -> Boolean)? = null,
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
                val window = LocalWindowInfo.current
                val hostWindow =
                    if (windowFocused == null) window
                    else
                        object : WindowInfo by window {
                            override val isWindowFocused: Boolean
                                get() = windowFocused()
                        }
                CompositionLocalProvider(
                    LocalInputModeManager provides input,
                    LocalWindowInfo provides hostWindow,
                ) {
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
                                pushDiagnostics = pushDiagnostics,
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
            awaitLabel("Credit balance", 5_000)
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
    fun personalInstructionsReturnsFocusInTheModeActiveWhenSettingsRegainsWindowFocus() {
        InstructionsApiFixture().use { instructions ->
            app.instructionsService = instructions.service.personalInstructions
            var windowFocused by mutableStateOf(true)
            withSettingsSession(windowFocused = { windowFocused }) { focus, setMode, _, _ ->
                val label = "Personal instructions"
                for ((openMode, returnMode) in modeCombinations) {
                    activateRow(focus, openMode, setMode, compose.settingsRow(label))
                    waitTag("instructions_editor")
                    // Keep the host window unfocused across dismissal and the input mode change.
                    onIdle { windowFocused = false }
                    text("Cancel").performClick()
                    waitGone(hasTestTag("personal_instructions"))
                    text(label).assertIsNotFocused()
                    onIdle { setMode(returnMode) }
                    text(label).assertIsNotFocused()
                    onIdle { windowFocused = true }
                    assertReturnFocus(label, returnMode, setMode)
                }
            }
        }
    }

    @Test
    @KeyboardInput
    fun settingsOverviewSignOutCancelCoversAllInputModesAndConfirmRetires() {
        withSettingsSession { focus, setMode, _, _ ->
            val signOut = compose.settingsRow("Sign out")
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
            awaitLabel(app.getString(SelectionR.string.auth_sign_out_failed), 5_000)
            text("Sign out").performScrollTo().assertIsNotFocused()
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
            activateRow(
                focus,
                InputMode.Keyboard,
                setMode,
                compose.settingsRow("Developer options"),
            )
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
    fun restoredDeveloperOptionsWaitsForAccessAndReturnsToAccountOnRevocation() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        withSettingsSession { focus, setMode, _, replaceSession ->
            activateRow(
                focus,
                InputMode.Keyboard,
                setMode,
                compose.settingsRow("Developer options"),
            )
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
            activateRow(focus, InputMode.Keyboard, setMode, compose.settingsRow("Model usage"))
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

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun restoredDeveloperOptionsPreservesScrollPositionAndDoesNotTransferOffsetOnDenial() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val pushDiagnostics: @Composable ColumnScope.() -> Unit = {
            PushDiagnosticsSettings(app.pushDiagnostics, 0)
        }
        withSettingsSession(pushDiagnostics = pushDiagnostics) { _, setMode, _, replaceSession ->
            onIdle { setMode(InputMode.Touch) }
            val developerRow = compose.settingsRow("Developer options")
            val overviewAnchorTop = text("Time zone").displayedBounds().top
            developerRow.performClick()
            awaitLabel("Push diagnostics", 5_000)
            val initialCommitTop = text("Build commit").displayedBounds().top
            val registration = text("Registration result").performScrollTo()
            val diagnosticsTop = text("Push diagnostics").displayedBounds().top
            val registrationTop = registration.displayedBounds().top
            val scrolledCommitTop = text("Build commit").bounds().top
            assertTrue(
                "Expected Developer options to scroll past the placeholder range",
                initialCommitTop - scrolledCommitTop > 200.dp,
            )

            val loading = desc("Refreshing feature switches")
            fun checkPending() {
                assertDisplayedWithout(
                    "Developer options",
                    "Build commit",
                    "Feature switches",
                    "Push diagnostics",
                )
                loading.assertIsDisplayed().assertHasNoClickAction()
            }
            restoreWithPendingAccess(replaceSession, pending = ::checkPending)
            awaitLabel("Push diagnostics", 5_000)
            loading.assertDoesNotExist()
            assertEquals(diagnosticsTop, text("Push diagnostics").displayedBounds().top)
            assertEquals(registrationTop, text("Registration result").displayedBounds().top)
            assertEquals(scrolledCommitTop, text("Build commit").bounds().top)

            app.settings.enabledFeatureSwitches = emptyList()
            restoreWithPendingAccess(replaceSession, pending = ::checkPending)
            awaitLabel("Time zone", 5_000)
            assertMissing(
                "Developer options",
                "Build commit",
                "Feature switches",
                "Push diagnostics",
            )
            loading.assertDoesNotExist()
            assertEquals(overviewAnchorTop, text("Time zone").displayedBounds().top)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun restoredModelUsagePreservesScrollPositionAndDoesNotTransferOffsetOnDenial() {
        app.settings.enabledFeatureSwitches = listOf("usageSubscriptionTokens")
        val payload = multiModelUsageJson(count = 12)
        val usageGate = AtomicReference<LatchGate?>(null)
        val usageRequests = AtomicInteger(0)
        app.transport.interceptCommandPath("/api/usage/subscription-tokens") {
            usageRequests.incrementAndGet()
            usageGate.get()?.hold(10)
            payload.toJsonResponse()
        }
        withSettingsSession { _, setMode, _, replaceSession ->
            onIdle { setMode(InputMode.Touch) }
            val usageRow = compose.settingsRow("Model usage")
            val overviewAnchorTop = text("Subscriptions").displayedBounds().top
            usageRow.performClick()
            awaitLabel("Model 01", 5_000)
            val initialTotalsTop = text("Total tokens").displayedBounds().top
            val lastModel = text("Model 12").performScrollTo()
            val lastModelTop = lastModel.displayedBounds().top
            val scrolledTotalsTop = text("Total tokens").bounds().top
            assertTrue(
                "Expected Model usage to scroll below the placeholder range",
                initialTotalsTop - scrolledTotalsTop > 400.dp,
            )

            val loading = desc("Refreshing model usage")
            fun checkPending() {
                assertDisplayedWithout("Model usage", "Model 12", "Total tokens")
                text("Today").assertIsDisplayed().assertIsNotEnabled()
                loading.assertIsDisplayed().assertHasNoClickAction()
            }
            val gate = LatchGate()
            usageGate.set(gate)
            try {
                releaseLatches(gate.release) {
                    restoreWithPendingAccess(replaceSession) {
                        checkPending()
                        assertEquals(1L, gate.started.count)
                    }
                    waitMainIdle("Granted access starts the usage read", 5_000) {
                        gate.started.count == 0L
                    }
                    desc("Back").assertIsDisplayed().assertIsEnabled()
                    text("Today").assertIsEnabled()
                    loading.assertIsDisplayed()
                    assertMissing("Model 12", "Total tokens")
                }
            } finally {
                usageGate.set(null)
            }
            awaitLabel("Model 12", 5_000)
            loading.assertDoesNotExist()
            assertEquals(lastModelTop, text("Model 12").displayedBounds().top)
            assertEquals(scrolledTotalsTop, text("Total tokens").bounds().top)

            val readsBeforeDenial = usageRequests.get()
            app.settings.enabledFeatureSwitches = emptyList()
            restoreWithPendingAccess(replaceSession, pending = ::checkPending)
            awaitLabel("Subscriptions", 5_000)
            assertMissing("Model usage", "Model 12", "Total tokens")
            loading.assertDoesNotExist()
            assertEquals(readsBeforeDenial, usageRequests.get())
            assertEquals(overviewAnchorTop, text("Subscriptions").displayedBounds().top)
        }
    }

    private fun multiModelUsageJson(count: Int): String {
        val models =
            (1..count).joinToString(",") { index ->
                val number = index.toString().padStart(2, '0')
                val scale = count - index + 1
                val input = scale * 2_000.0
                val output = scale * 2_000.0
                val cacheRead = scale * 5_000.0
                val cacheWrite = scale * 1_000.0
                val total = input + output + cacheRead + cacheWrite
                """{"modelKey":"model-$number","label":"Model $number","totalTokens":$total,"inputTokens":$input,"outputTokens":$output,"cacheReadTokens":$cacheRead,"cacheWriteTokens":$cacheWrite,"requests":2.0}"""
            }
        val unitSum = (1..count).sum()
        val input = unitSum * 2_000.0
        val output = unitSum * 2_000.0
        val cacheRead = unitSum * 5_000.0
        val cacheWrite = unitSum * 1_000.0
        val total = input + output + cacheRead + cacheWrite
        val requests = count * 2.0
        return """{"period":{"start":"2026-12-13T00:00:00.000Z","end":"2026-12-13T23:59:59.000Z"},"granularity":"hour","timezone":"UTC","totals":{"totalTokens":$total,"inputTokens":$input,"outputTokens":$output,"cacheReadTokens":$cacheRead,"cacheWriteTokens":$cacheWrite,"requests":$requests},"models":[$models],"buckets":[{"bucketStart":"2026-12-13T09:00:00.000Z","bucketKey":"b0","label":"09:00","totalTokens":$total,"requests":$requests,"byModel":[{"modelKey":"model-01","totalTokens":${count * 10_000.0},"inputTokens":${count * 2_000.0},"outputTokens":${count * 2_000.0},"cacheReadTokens":${count * 5_000.0},"cacheWriteTokens":${count * 1_000.0},"requests":2.0}]}]}"""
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
            activateRow(
                focus,
                InputMode.Touch,
                setMode,
                compose.settingsRow("Account and security"),
            )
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

    private companion object {
        const val SETTINGS_MODEL_CATALOG =
            """{"preference":{"selectedModel":null,"serviceTier":null,"modelSettings":{},"selectedImageModel":null},"models":[{"id":"auto","name":"Okou","shortName":"Okou","provider":"built-in"},{"id":"gpt-test","name":"GPT Test","shortName":"GPT Test","provider":"codex"}]}"""
    }
}
