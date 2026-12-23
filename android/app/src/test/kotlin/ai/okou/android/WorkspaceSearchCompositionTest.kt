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
        domain: String,
        count: Int?,
        beforeComposing: () -> Unit = {},
    ) {
        val field = tag("chat_search_query")
        field.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText(keyword, 1)) }
        beforeComposing()
        assertSearchCount(domain, count)
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        field.assertTextContains(keyword + "bu").assertIsFocused()
        assertSearchCount(domain, count)
    }

    @Test
    fun removedWorkflowDropsOutOfAllWhileComposing() = checkWorkflowRemoval(WorkspaceSearchType.All)

    @Test
    fun workflowCountTracksTheDirectoryWhileComposing() =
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

            startComposing("release", "Workflows", 2)
            val original = fixture.releaseTitle
            fixture.releaseTitle = "Updated release plan"
            compose.runOnIdle { model.realtimeChanged(resync = true) }
            waitIdle {
                val state = model.state.value
                !state.catalogRefreshing &&
                    state.catalog?.any { it.displayName == fixture.releaseTitle } == true
            }
            text(original).assertIsDisplayed()
            assertSearchCount("Workflows", 2)

            fixture.releaseInCatalog = false
            compose.runOnIdle { model.realtimeChanged(resync = true) }

            assertSearchCount("Workflows", 1)
            text(original).assertDoesNotExist()
            text(fixture.sharedTitle).assertIsDisplayed()
            tag("chat_search_query").assertTextContains("releasebu").assertIsFocused()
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

        startComposing("Mac", "Computers", 2)
        text(shared.displayName).assertIsDisplayed()
        compose.runOnIdle {
            devices = listOf(mine, added)
            assertTrue(
                invalidations.tryEmit(RemoteDeviceRealtimeInvalidation(remoteDevices = true)),
            )
        }

        assertSearchCount("Computers", 1)
        text(mine.displayName).assertIsDisplayed()
        text(shared.displayName).assertDoesNotExist()
        text(added.displayName).assertDoesNotExist()
        tag("chat_search_query").assertTextContains("Macbu").assertIsFocused()
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("", 1)) }
        assertSearchCount("Computers", 2)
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
            startComposing("Quarterly", "Connectors", 2)
            text(custom.displayName).assertIsDisplayed()
            text("Google Calendar").assertIsDisplayed()
            fixture.removeCustomConnector(custom.id)
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            compose.runOnIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            assertSearchCount("Connectors", 0)
            text(custom.displayName).assertDoesNotExist()
            text("Google Calendar").assertDoesNotExist()
            tag("chat_search_query").assertTextContains("Quarterlybu").assertIsFocused()
        }
    }

    @Test
    fun delayedFirstConnectorHitDoesNotConfirmAnEmptySearchWhileComposing() =
        checkDelayedDiscovery("Drive", total = 1) {
            text("No matching results").assertDoesNotExist()
        }

    @Test
    fun partialConnectorPreviewDoesNotBecomeATotalWhileComposing() =
        checkDelayedDiscovery("Google", total = 2) { text("Google Calendar").assertIsDisplayed() }

    private fun checkDelayedDiscovery(keyword: String, total: Int, checkPreview: () -> Unit) {
        val discovery = CountDownLatch(1)
        compose.withConnectorHub(
            initialType = WorkspaceSearchType.All,
            configure = { it.keywordDiscoveryGate = discovery },
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { _, model ->
            startComposing(keyword, "Connectors", null) {
                waitIdle {
                    val state = model.uiState.value
                    state.connected.data != null &&
                        state.customConnectors.data != null &&
                        state.matches?.entries?.startedAt != null
                }
                checkPreview()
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
            startComposing("Google", "Connectors", 3)
            text(custom.displayName).assertIsDisplayed()
            fixture.rejectCustomConnectorsStatus = 403
            compose.runOnIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            waitGone(hasText(custom.displayName))
            assertSearchCount("Connectors", null)
            text("Google Drive").assertIsDisplayed()
            tag("chat_search_query").assertTextContains("Googlebu").assertIsFocused()
        }
    }
}
