package ai.okou.android

import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.assertSearchCount
import ai.okou.android.connectors.withConnectorHub
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTouchInput
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h840dp", application = TestOkouApplication::class)
internal class WorkspaceSearchCompositionTest : ActivityComposeFixture() {
    private val ime = TestImeController()

    private fun startComposing(
        keyword: String,
        checkPreview: () -> Unit,
    ) {
        val field = tag("chat_search_query")
        field.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText(keyword, 1)) }
        checkPreview()
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        field.assertTextContains(keyword + "bu").assertIsFocused()
        checkPreview()
    }

    @Test
    fun removedWorkflowDropsOutOfAllWhileComposing() = checkWorkflowRemoval(WorkspaceSearchType.All)

    @Test
    fun removedWorkflowDropsOutOfTheDirectoryWhileComposing() =
        checkWorkflowRemoval(WorkspaceSearchType.Workflows)

    private fun checkWorkflowRemoval(type: WorkspaceSearchType) {
        WorkflowApiFixture().use { fixture ->
            val model = compose.runOnUiThread {
                compose.activity.viewModelStore
                    .testModel {
                        WorkflowModel(fixture.service.workflowService, { true }, { throw it })
                    }
                    .apply {
                        if (type == WorkspaceSearchType.All) searchVisibilityChanged(true)
                        else visibilityChanged(true)
                        foregroundChanged(true)
                    }
            }
            compose.setOkouContent {
                InterceptPlatformTextInput(ime.interceptor) {
                    WorkspaceHubStandalone(initialType = type, workflows = model)
                }
            }

            val original = fixture.releaseTitle
            fun checkBoth() {
                waitExists(hasText(original))
                text(original).assertIsDisplayed()
                text(fixture.sharedTitle).assertIsDisplayed()
                if (type == WorkspaceSearchType.All) assertSearchCount("Workflows", 2)
            }
            startComposing("elease", ::checkBoth)
            fixture.releaseTitle = "Updated release plan"
            compose.runOnIdle { model.realtimeChanged(resync = true) }
            waitIdle {
                val state = model.state.value
                !state.catalogRefreshing &&
                    state.catalog?.any { it.displayName == fixture.releaseTitle } == true
            }
            checkBoth()

            fixture.releaseInCatalog = false
            compose.runOnIdle { model.realtimeChanged(resync = true) }

            waitGone(hasText(original))
            if (type == WorkspaceSearchType.All) assertSearchCount("Workflows", 1)
            text(original).assertDoesNotExist()
            text(fixture.sharedTitle).assertIsDisplayed()
            tag("chat_search_query").assertTextContains("eleasebu").assertIsFocused()
        }
    }

    @Test
    fun withdrawnComputerLeavesAllWhileComposing() = checkComputerRemoval(WorkspaceSearchType.All)

    @Test
    fun withdrawnComputerLeavesTheDirectoryWhileComposing() =
        checkComputerRemoval(WorkspaceSearchType.Computers)

    private fun checkComputerRemoval(type: WorkspaceSearchType) {
        val invalidations =
            MutableSharedFlow<RemoteDeviceRealtimeInvalidation>(extraBufferCapacity = 1)
        val mine = ownedDevice()
        val shared = mine.copy(id = "shared", displayName = "Shared Mac", sharedWithMe = true)
        val added = shared.copy(id = "new", displayName = "New Mac")
        var devices = listOf(mine, shared)
        val model = compose.runOnUiThread {
            compose.activity.viewModelStore.testModel {
                RemoteDeviceDirectoryModel(
                    service = StubDirectoryService(listHandler = { devices }),
                    authorized = { true },
                    realtimeInvalidations = invalidations,
                    onSessionFailure = { throw it },
                )
            }
        }
        compose.setOkouContent {
            InterceptPlatformTextInput(ime.interceptor) {
                WorkspaceHubStandalone(initialType = type, computers = model)
            }
        }

        startComposing("ac") {
            waitExists(hasText(shared.displayName))
            text(shared.displayName).assertIsDisplayed()
            if (type == WorkspaceSearchType.All) assertSearchCount("Computers", 2)
        }
        compose.runOnIdle {
            devices = listOf(mine, added)
            assertTrue(
                invalidations.tryEmit(RemoteDeviceRealtimeInvalidation(remoteDevices = true)),
            )
        }

        waitGone(hasText(shared.displayName))
        if (type == WorkspaceSearchType.All) assertSearchCount("Computers", 1)
        text(mine.displayName).assertIsDisplayed()
        text(shared.displayName).assertDoesNotExist()
        text(added.displayName).assertDoesNotExist()
        tag("chat_search_query").assertTextContains("acbu").assertIsFocused()
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("", 1)) }
        waitExists(hasText(added.displayName))
        if (type == WorkspaceSearchType.All) assertSearchCount("Computers", 2)
        text(added.displayName).assertIsDisplayed()
    }

    @Test
    fun withdrawnConnectorMatchesLeaveAllWhileComposing() =
        checkConnectorRemoval(WorkspaceSearchType.All)

    @Test
    fun withdrawnConnectorMatchesLeaveTheDirectoryWhileComposing() =
        checkConnectorRemoval(WorkspaceSearchType.Connectors)

    private fun checkConnectorRemoval(type: WorkspaceSearchType) {
        val custom =
            FixtureCustomConnector(
                "52000000-0000-4000-8000-000000000002",
                "_quarterly",
                "Quarterly Reports",
            )
        compose.withConnectorHub(
            initialType = type,
            configure = {
                it.addCustomConnector(custom)
                it.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Quarterly planning")
            },
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { fixture, model ->
            startComposing("Quarterly") {
                waitExists(hasText(custom.displayName))
                waitExists(hasText("Google Calendar"))
                if (type == WorkspaceSearchType.All) assertSearchCount("Connectors", 2)
            }
            fixture.removeCustomConnector(custom.id)
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            compose.runOnIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            if (type == WorkspaceSearchType.All) {
                waitExists(hasText("No results"))
                assertSearchCount("Connectors", null)
            } else {
                waitExists(hasText("No matching connectors"))
            }
            text(custom.displayName).assertDoesNotExist()
            text("Google Calendar").assertDoesNotExist()
            tag("chat_search_query").assertTextContains("Quarterlybu").assertIsFocused()
        }
    }

    @Test
    fun delayedFirstConnectorHitDoesNotConfirmAnEmptySearchWhileComposing() =
        checkDelayedDiscovery("Drive", total = 1) {
            text("No results").assertDoesNotExist()
        }

    @Test
    fun partialConnectorPreviewDoesNotBecomeATotalWhileComposing() =
        checkDelayedDiscovery("oogle", total = 2) { text("Google Calendar").assertIsDisplayed() }

    private fun checkDelayedDiscovery(keyword: String, total: Int, checkPreview: () -> Unit) {
        val discovery = CountDownLatch(1)
        compose.withConnectorHub(
            initialType = WorkspaceSearchType.All,
            configure = { it.keywordDiscoveryGate = discovery },
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { _, model ->
            startComposing(keyword) {
                waitIdle {
                    val state = model.uiState.value
                    state.connected.data != null &&
                        state.customConnectors.data != null &&
                        state.matches?.entries?.startedAt != null
                }
                checkPreview()
                assertSearchCount("Connectors", null)
            }
            discovery.countDown()
            waitIdle {
                model.uiState.value.matches?.entries?.data?.entries?.any {
                    it.slug == "google-drive"
                } == true
            }
            checkPreview()
            text("Google Drive").assertDoesNotExist()
            assertSearchCount("Connectors", null)

            compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("", 1)) }
            assertSearchCount("Connectors", total)
            text("Google Drive").assertIsDisplayed()
        }
    }

    @Test
    fun deniedCustomCatalogDropsItsHitAndTotalWhileComposing() {
        val custom =
            FixtureCustomConnector(
                "52000000-0000-4000-8000-000000000001",
                "_reports",
                "Google Reports",
            )
        compose.withConnectorHub(
            initialType = WorkspaceSearchType.All,
            configure = { it.addCustomConnector(custom) },
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { fixture, model ->
            startComposing("oogle") {
                assertSearchCount("Connectors", 3)
                text(custom.displayName).assertIsDisplayed()
            }
            fixture.rejectCustomConnectorsStatus = 403
            compose.runOnIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            waitGone(hasText(custom.displayName))
            assertSearchCount("Connectors", null)
            text("Google Drive").assertIsDisplayed()
            tag("chat_search_query").assertTextContains("ooglebu").assertIsFocused()
        }
    }
}
