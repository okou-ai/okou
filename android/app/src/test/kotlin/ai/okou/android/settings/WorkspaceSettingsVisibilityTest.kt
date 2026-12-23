package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouNavDisplay
import ai.okou.android.OkouTheme
import ai.okou.android.SettingsApiFixture
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.state.SettingsDestination
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class WorkspaceSettingsVisibilityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private sealed interface HostRoute {
        data object Workspace : HostRoute

        data class Settings(val destination: SettingsDestination) : HostRoute
    }

    private fun newSettingsModel(
        api: ChatListApiFixture,
        store: ViewModelStore,
        dataScope: CoroutineScope,
        key: String,
    ): WorkspaceSettingsModel {
        val file = temporary.newFolder().resolve("$key.preferences_pb")
        val defaultModelStore =
            DefaultModelStore(
                PreferenceDataStoreFactory.create(scope = dataScope) { file },
                dataScope,
            )
        return WorkspaceSettingsModel(
                service = api.service,
                identity = api.identity,
                defaultModelStore = defaultModelStore,
                initialWorkspaceAdmin = true,
                readWorkspaceAdmin = { true },
                authorized = { true },
                onSessionFailure = { throw it },
            )
            .also { store.put(key, it) }
    }

    private fun applyOnIdle(block: () -> Unit) = compose.runOnIdle {
        block()
        Snapshot.sendApplyNotifications()
    }

    private fun awaitCondition(label: String, timeoutMillis: Long = 5_000, check: () -> Boolean) {
        compose.waitUntil(conditionDescription = label, timeoutMillis = timeoutMillis) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            if (!compose.mainClock.autoAdvance) {
                compose.mainClock.advanceTimeByFrame()
            }
            check()
        }
    }

    @Test
    fun animatedExitStopsReadsImmediatelyRetainsCreditAndModelUsageThenResetsAfterUnmount() {
        val store = ViewModelStore()
        val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ChatListApiFixture().use { api ->
            val fixture =
                SettingsApiFixture(api).apply {
                    enabledFeatureSwitches = listOf("usageSubscriptionTokens")
                }
            val model = newSettingsModel(api, store, dataScope, "animated-exit")
            val activeDestination =
                mutableStateOf<SettingsDestination?>(SettingsDestination.CreditUsage)
            var mountedCount = 0
            try {
                compose.mainClock.autoAdvance = false
                compose.setContent {
                    var mountedSettingsScenes by remember { mutableIntStateOf(0) }
                    val settingsMounted = remember { { mountedSettingsScenes > 0 } }
                    val destination = activeDestination.value
                    val backStack =
                        if (destination != null) {
                            listOf(HostRoute.Workspace, HostRoute.Settings(destination))
                        } else {
                            listOf(HostRoute.Workspace)
                        }
                    OkouTheme(dark = false) {
                        WorkspaceSettingsVisibility(model, destination, settingsMounted)
                        OkouNavDisplay(
                            backStack = backStack,
                            modifier = Modifier.fillMaxSize(),
                            enabled = true,
                        ) { route ->
                            when (route) {
                                HostRoute.Workspace -> Box(Modifier.fillMaxSize()) { Text("Home") }
                                is HostRoute.Settings -> {
                                    DisposableEffect(Unit) {
                                        mountedSettingsScenes++
                                        mountedCount = mountedSettingsScenes
                                        onDispose {
                                            mountedSettingsScenes--
                                            mountedCount = mountedSettingsScenes
                                        }
                                    }
                                    val scroll = rememberScrollState()
                                    Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                                        when (route.destination) {
                                            SettingsDestination.CreditUsage ->
                                                CreditUsagePage(
                                                    workspaceName = "Acme",
                                                    model = model.creditUsage,
                                                    timezone = "UTC",
                                                    showTeamTab = true,
                                                    orgMembers = emptyList(),
                                                    scroll = scroll,
                                                    onOpenChat = {},
                                                )
                                            SettingsDestination.ModelUsage ->
                                                ModelUsagePage(
                                                    workspaceName = "Acme",
                                                    model = model.modelUsage,
                                                    timezone = "UTC",
                                                )
                                            else -> Text(route.destination.name)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                awaitCondition("CreditUsage loads") {
                    model.creditUsage.state.value.myData.value != null
                }
                applyOnIdle { model.creditUsage.selectRange(ModelUsageRange.Last7Days) }
                awaitCondition("CreditUsage Last7Days loads") {
                    model.creditUsage.state.value.myRange == ModelUsageRange.Last7Days &&
                        model.creditUsage.state.value.myData.value != null &&
                        !model.creditUsage.state.value.myData.refreshing
                }
                val callsBeforeExit = fixture.creditUsageRecordReads.size

                // Begin animated exit out of Settings. Mid-transition the exiting scene is still
                // mounted, active reads stop immediately, and loaded rows stay intact without
                // page-local retainLivePageContent.
                applyOnIdle { activeDestination.value = null }
                compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis / 3L)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, mountedCount)
                assertEquals(ModelUsageRange.Last7Days, model.creditUsage.state.value.myRange)
                assertNotNull(model.creditUsage.state.value.myData.value)
                assertFalse(model.creditUsage.state.value.myData.refreshing)
                assertEquals(
                    1,
                    compose
                        .onAllNodesWithText(
                            "Quarterly forecast",
                            substring = true,
                            useUnmergedTree = true,
                        )
                        .fetchSemanticsNodes()
                        .size,
                )
                assertEquals(callsBeforeExit, fixture.creditUsageRecordReads.size)

                // Finish exit animation: once the Settings scene unmounts, leaveSettings() resets
                // transient tab/range state cleanly.
                compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis.toLong() + 100L)
                awaitCondition("CreditUsage exit unmounts and resets") {
                    mountedCount == 0 &&
                        model.creditUsage.state.value.myRange == ModelUsageRange.Today &&
                        model.creditUsage.state.value.myData.value == null
                }

                // Verify ModelUsagePage also stays intact mid-exit and resets only after unmount.
                applyOnIdle { activeDestination.value = SettingsDestination.ModelUsage }
                awaitCondition("ModelUsage loads") {
                    model.modelUsage.state.value.data.value != null
                }
                applyOnIdle { model.modelUsage.selectRange(ModelUsageRange.Last7Days) }
                awaitCondition("ModelUsage Last7Days loads") {
                    model.modelUsage.state.value.selectedRange == ModelUsageRange.Last7Days &&
                        model.modelUsage.state.value.data.value != null &&
                        !model.modelUsage.state.value.data.refreshing
                }

                // Fast responses can leave the push in flight. Settle it before timing the pop.
                compose.mainClock.autoAdvance = true
                compose.runOnIdle { assertEquals(1, mountedCount) }
                compose.mainClock.autoAdvance = false

                val modelCallsBeforeExit = fixture.modelUsageReads.size
                applyOnIdle { activeDestination.value = null }
                compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis / 3L)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, mountedCount)
                assertEquals(ModelUsageRange.Last7Days, model.modelUsage.state.value.selectedRange)
                assertNotNull(model.modelUsage.state.value.data.value)
                assertFalse(model.modelUsage.state.value.data.refreshing)
                assertEquals(
                    1,
                    compose
                        .onAllNodesWithText("170K", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .size,
                )
                assertEquals(modelCallsBeforeExit, fixture.modelUsageReads.size)

                compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis.toLong() + 100L)
                awaitCondition("ModelUsage exit unmounts and resets") {
                    mountedCount == 0 &&
                        model.modelUsage.state.value.selectedRange == ModelUsageRange.Today &&
                        model.modelUsage.state.value.data.value == null
                }
            } finally {
                compose.mainClock.autoAdvance = true
                store.clear()
                dataScope.cancel()
            }
        }
    }

    @Test
    fun rapidReentryMidExitFlushesPriorResetBeforeShowAndDoesNotResetNewVisit() {
        val store = ViewModelStore()
        val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ChatListApiFixture().use { api ->
            SettingsApiFixture(api)
            val model = newSettingsModel(api, store, dataScope, "rapid-reentry")
            val activeDestination =
                mutableStateOf<SettingsDestination?>(SettingsDestination.CreditUsage)
            var mountedCount = 0
            try {
                compose.mainClock.autoAdvance = false
                compose.setContent {
                    var mountedSettingsScenes by remember { mutableIntStateOf(0) }
                    val settingsMounted = remember { { mountedSettingsScenes > 0 } }
                    val destination = activeDestination.value
                    val backStack =
                        if (destination != null) {
                            listOf(HostRoute.Workspace, HostRoute.Settings(destination))
                        } else {
                            listOf(HostRoute.Workspace)
                        }
                    OkouTheme(dark = false) {
                        WorkspaceSettingsVisibility(model, destination, settingsMounted)
                        OkouNavDisplay(
                            backStack = backStack,
                            modifier = Modifier.fillMaxSize(),
                            enabled = true,
                        ) { route ->
                            when (route) {
                                HostRoute.Workspace -> Box(Modifier.fillMaxSize()) { Text("Home") }
                                is HostRoute.Settings -> {
                                    DisposableEffect(Unit) {
                                        mountedSettingsScenes++
                                        mountedCount = mountedSettingsScenes
                                        onDispose {
                                            mountedSettingsScenes--
                                            mountedCount = mountedSettingsScenes
                                        }
                                    }
                                    val scroll = rememberScrollState()
                                    Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                                        if (route.destination == SettingsDestination.CreditUsage) {
                                            CreditUsagePage(
                                                workspaceName = "Acme",
                                                model = model.creditUsage,
                                                timezone = "UTC",
                                                showTeamTab = true,
                                                orgMembers = emptyList(),
                                                scroll = scroll,
                                                onOpenChat = {},
                                            )
                                        } else {
                                            Text(route.destination.name)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                awaitCondition("Initial CreditUsage loads") {
                    model.creditUsage.state.value.myData.value != null
                }
                applyOnIdle { model.creditUsage.selectRange(ModelUsageRange.Last7Days) }
                awaitCondition("Last7Days loads") {
                    model.creditUsage.state.value.myRange == ModelUsageRange.Last7Days &&
                        model.creditUsage.state.value.myData.value != null
                }

                // Start exit, then immediately re-enter the SAME destination mid-exit (rewinding
                // OkouNavDisplay without disposing CreditUsagePage). The prior visit must reset to
                // Today before CreditUsagePage re-enters show(), and settling must not wipe the
                // new visit.
                applyOnIdle { activeDestination.value = null }
                compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis / 3L)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, mountedCount)

                applyOnIdle { activeDestination.value = SettingsDestination.CreditUsage }
                compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis.toLong() + 100L)
                awaitCondition("Rewound CreditUsage resets to Today and reloads") {
                    model.creditUsage.state.value.myRange == ModelUsageRange.Today &&
                        model.creditUsage.state.value.myData.value != null
                }

                // Select BillingPeriod on the new visit, start exit again, and rapidly re-enter a
                // DIFFERENT Settings page (Overview): old CreditUsage scene supersedes and unmounts
                // without clearing the new visit or leaving CreditUsage stuck on BillingPeriod.
                applyOnIdle { model.creditUsage.selectRange(ModelUsageRange.BillingPeriod) }
                awaitCondition("BillingPeriod loads") {
                    model.creditUsage.state.value.myRange == ModelUsageRange.BillingPeriod
                }
                applyOnIdle { activeDestination.value = null }
                compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis / 3L)
                shadowOf(Looper.getMainLooper()).idle()
                applyOnIdle { activeDestination.value = SettingsDestination.Overview }
                compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis.toLong() + 100L)
                awaitCondition("Overview re-entry resets prior CreditUsage cleanly") {
                    mountedCount == 1 &&
                        model.creditUsage.state.value.myRange == ModelUsageRange.Today &&
                        model.creditUsage.state.value.myData.value == null
                }
            } finally {
                compose.mainClock.autoAdvance = true
                store.clear()
                dataScope.cancel()
            }
        }
    }

    @Test
    fun modelSwapDuringInFlightExitFinalizesLeaveSettingsOnDepartingModel() {
        val store = ViewModelStore()
        val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ChatListApiFixture().use { api ->
            SettingsApiFixture(api)
            val firstModel = newSettingsModel(api, store, dataScope, "workspace-a")
            val secondModel = newSettingsModel(api, store, dataScope, "workspace-b")
            val currentModel = mutableStateOf<WorkspaceSettingsModel?>(firstModel)
            val destination = mutableStateOf<SettingsDestination?>(SettingsDestination.CreditUsage)
            val mounted = mutableStateOf(true)
            try {
                compose.setContent {
                    OkouTheme(dark = false) {
                        WorkspaceSettingsVisibility(
                            model = currentModel.value,
                            destination = destination.value,
                            settingsMounted = { mounted.value },
                        )
                    }
                }
                applyOnIdle {
                    firstModel.creditUsage.show(timezone = "UTC", isAdmin = true, foreground = true)
                    firstModel.creditUsage.selectRange(ModelUsageRange.Last7Days)
                }
                awaitCondition("First model loads Last7Days") {
                    firstModel.creditUsage.state.value.myRange == ModelUsageRange.Last7Days &&
                        firstModel.creditUsage.state.value.myData.value != null
                }

                // Exit Settings while scene is still mounted (deferred reset pending).
                applyOnIdle { destination.value = null }
                compose.waitForIdle()
                assertEquals(ModelUsageRange.Last7Days, firstModel.creditUsage.state.value.myRange)
                assertNotNull(firstModel.creditUsage.state.value.myData.value)

                // Swap model (workspace switch / sign-out) before the exit animation finishes:
                // outer DisposableEffect must still finalize leaveSettings() on firstModel.
                applyOnIdle { currentModel.value = secondModel }
                compose.waitForIdle()
                assertEquals(ModelUsageRange.Today, firstModel.creditUsage.state.value.myRange)
                assertNull(firstModel.creditUsage.state.value.myData.value)
                assertTrue(mounted.value)
            } finally {
                store.clear()
                dataScope.cancel()
            }
        }
    }
}
