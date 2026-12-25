package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.chat.WorkspaceSearchType as SearchType
import ai.okou.android.connectors.withConnectorHub
import ai.okou.android.remotedevices.*
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.*
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h840dp", application = TestOkouApplication::class)
internal class WorkspaceSearchCompositionTest : ActivityComposeFixture() {
    private val ime = TestImeController()

    private fun startComposing(keyword: String, checkPreview: () -> Unit) {
        val field = tag("chat_search_query")
        field.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        ime.runConnection { commitText(keyword, 1) }
        checkPreview()
        ime.runConnection { setComposingText("bu", 1) }
        field.assertTextContains(keyword + "bu").assertIsFocused()
        checkPreview()
    }

    @Test fun removedWorkflowDropsOutOfAllWhileComposing() = checkWorkflowRemoval(SearchType.All)

    @Test
    fun removedWorkflowDropsOutOfTheDirectoryWhileComposing() =
        checkWorkflowRemoval(SearchType.Workflows)

    private fun checkWorkflowRemoval(type: SearchType): Unit =
        WorkflowApiFixture().use { fixture ->
            val model = compose.runOnUiThread {
                compose.activity.viewModelStore
                    .testModel {
                        WorkflowModel(fixture.service.workflowService, { true }, { throw it })
                    }
                    .apply {
                        if (type == SearchType.All) searchVisibilityChanged(true)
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
                assertDisplayed(text(original), text(fixture.sharedTitle))
                if (type == SearchType.All) assertSearchCount("Workflows", 2)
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
            if (type == SearchType.All) assertSearchCount("Workflows", 1)
            text(original).assertDoesNotExist()
            text(fixture.sharedTitle).assertIsDisplayed()
            tag("chat_search_query").assertTextContains("eleasebu").assertIsFocused()
        }

    @Test fun withdrawnComputerLeavesAllWhileComposing() = checkComputerRemoval(SearchType.All)

    @Test
    fun withdrawnComputerLeavesTheDirectoryWhileComposing() =
        checkComputerRemoval(SearchType.Computers)

    private fun checkComputerRemoval(type: SearchType) {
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
            awaitLabel(shared.displayName).assertIsDisplayed()
            if (type == SearchType.All) assertSearchCount("Computers", 2)
        }
        compose.runOnIdle {
            devices = listOf(mine, added)
            assertTrue(
                invalidations.tryEmit(RemoteDeviceRealtimeInvalidation(remoteDevices = true)),
            )
        }

        waitGone(hasText(shared.displayName))
        if (type == SearchType.All) assertSearchCount("Computers", 1)
        text(mine.displayName).assertIsDisplayed()
        assertMissing(text(shared.displayName), text(added.displayName))
        tag("chat_search_query").assertTextContains("acbu").assertIsFocused()
        ime.runConnection { commitText("", 1) }
        waitExists(hasText(added.displayName))
        if (type == SearchType.All) assertSearchCount("Computers", 2)
        text(added.displayName).assertIsDisplayed()
    }

    @Test
    fun withdrawnConnectorMatchesLeaveAllWhileComposing() = checkConnectorRemoval(SearchType.All)

    @Test
    fun withdrawnConnectorMatchesLeaveTheDirectoryWhileComposing() =
        checkConnectorRemoval(SearchType.Connectors)

    private fun checkConnectorRemoval(type: SearchType) {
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
                if (type == SearchType.All) assertSearchCount("Connectors", 2)
            }
            fixture.removeCustomConnector(custom.id)
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            onIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            if (type == SearchType.All) {
                waitExists(hasText("No results"))
                assertSearchCount("Connectors", null)
            } else {
                waitExists(hasText("No matching connectors"))
            }
            assertMissing(text(custom.displayName), text("Google Calendar"))
            tag("chat_search_query").assertTextContains("Quarterlybu").assertIsFocused()
        }
    }

    @Test
    fun delayedFirstConnectorHitDoesNotConfirmAnEmptySearchWhileComposing() =
        checkDelayedDiscovery("Drive", total = 1) { text("No results").assertDoesNotExist() }

    @Test
    fun partialConnectorPreviewDoesNotBecomeATotalWhileComposing() =
        checkDelayedDiscovery("oogle", total = 2) { text("Google Calendar").assertIsDisplayed() }

    private fun checkDelayedDiscovery(keyword: String, total: Int, checkPreview: () -> Unit) {
        val discovery = CountDownLatch(1)
        compose.withConnectorHub(
            initialType = SearchType.All,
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

            ime.runConnection { commitText("", 1) }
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
            initialType = SearchType.All,
            configure = { it.addCustomConnector(custom) },
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { fixture, model ->
            startComposing("oogle") {
                assertSearchCount("Connectors", 3)
                text(custom.displayName).assertIsDisplayed()
            }
            fixture.rejectCustomConnectorsStatus = 403
            onIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            waitGone(hasText(custom.displayName))
            assertSearchCount("Connectors", null)
            text("Google Drive").assertIsDisplayed()
            tag("chat_search_query").assertTextContains("ooglebu").assertIsFocused()
        }
    }
}
