package ai.okou.android

import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.SearchRefresh
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.chatChanges
import ai.okou.android.chat.searchCatalog
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.RemoteDeviceHostPresence
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.state.ComputersDirectoryState
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WorkspaceComputersNavigationTest {
    @Test
    fun selectedAndActiveHubDetailResolveComputers() {
        assertEquals(
            HubDetailKind.Computer,
            resolveSelectedHubDetail(
                hubSelectedWorkflowId = null,
                hubSelectedConnectorTarget = null,
                hubSelectedArtifactId = null,
                hubSelectedComputerId = "dev-1",
            ),
        )
        assertEquals(
            HubDetailKind.Computer,
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = true,
                searchType = WorkspaceSearchType.Computers,
            ),
        )
        assertNull(
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = false,
                searchType = WorkspaceSearchType.Computers,
            ),
        )
    }

    @Test
    fun fallbackBackStepClosesComputerDetailBeforeSearch() {
        assertEquals(
            WorkspaceFallbackBackStep.CloseHubComputerDetail,
            resolveFallbackBackStep(
                codeVisible = false,
                searchActive = true,
                selectedHubDetail = HubDetailKind.Computer,
                searchOwnsFallbackBack = true,
            ),
        )
    }

    @Test
    fun computeWorkspaceHubVisibilityTracksComputersCatalogSearchAndSelection() {
        val nav = WorkspaceNavigation(search = SearchRoute.Open)
        val computersDir = ComputersDirectoryState(deviceId = "dev-1")

        val catalog =
            computeWorkspaceHubVisibility(
                navigation = nav,
                workflowRoute = WorkflowsRoute(),
                artifactSelectedId = null,
                connectorDirectory = ConnectorDirectoryState(),
                computersDirectory = computersDir,
                activeHubSearchType = WorkspaceSearchType.Computers,
                activeHubSearchKeyword = "",
                showingDirectConnector = false,
                directConnectorSlug = null,
                wide = false,
                hasWorkflows = true,
                hasArtifacts = true,
                hasConnectors = true,
                hasComputers = true,
                hasListOwner = true,
            )
        assertTrue(catalog.searchComputersAvailable)
        assertEquals("dev-1", catalog.hubSelectedComputerId)
        assertEquals(HubDetailKind.Computer, catalog.selectedHubDetail)
        assertTrue(catalog.phoneHubDetailVisible)
        assertTrue(catalog.computersCatalogOpen)
        assertFalse(catalog.computersDirectoryVisible)
        assertFalse(catalog.computersAllSearchOpen)
        assertTrue(catalog.computersHubOpen)

        val phoneList =
            computeWorkspaceHubVisibility(
                navigation = nav,
                workflowRoute = WorkflowsRoute(),
                artifactSelectedId = null,
                connectorDirectory = ConnectorDirectoryState(),
                computersDirectory = ComputersDirectoryState(),
                activeHubSearchType = WorkspaceSearchType.Computers,
                activeHubSearchKeyword = "",
                showingDirectConnector = false,
                directConnectorSlug = null,
                wide = false,
                hasWorkflows = true,
                hasArtifacts = true,
                hasConnectors = true,
                hasComputers = true,
                hasListOwner = true,
            )
        assertTrue(phoneList.computersCatalogOpen)
        assertTrue(phoneList.computersDirectoryVisible)

        val wideDetail =
            computeWorkspaceHubVisibility(
                navigation = nav,
                workflowRoute = WorkflowsRoute(),
                artifactSelectedId = null,
                connectorDirectory = ConnectorDirectoryState(),
                computersDirectory = computersDir,
                activeHubSearchType = WorkspaceSearchType.Computers,
                activeHubSearchKeyword = "",
                showingDirectConnector = false,
                directConnectorSlug = null,
                wide = true,
                hasWorkflows = true,
                hasArtifacts = true,
                hasConnectors = true,
                hasComputers = true,
                hasListOwner = true,
            )
        assertTrue(wideDetail.computersCatalogOpen)
        assertTrue(wideDetail.computersDirectoryVisible)

        val allSearch =
            computeWorkspaceHubVisibility(
                navigation = nav,
                workflowRoute = WorkflowsRoute(),
                artifactSelectedId = null,
                connectorDirectory = ConnectorDirectoryState(),
                computersDirectory = ComputersDirectoryState(),
                activeHubSearchType = WorkspaceSearchType.All,
                activeHubSearchKeyword = "studio",
                showingDirectConnector = false,
                directConnectorSlug = null,
                wide = true,
                hasWorkflows = true,
                hasArtifacts = true,
                hasConnectors = true,
                hasComputers = true,
                hasListOwner = true,
            )
        assertFalse(allSearch.computersCatalogOpen)
        assertFalse(allSearch.computersDirectoryVisible)
        assertTrue(allSearch.computersAllSearchOpen)
        assertTrue(allSearch.computersHubOpen)
    }

    @Test
    fun computerSearchCatalogOrdersOwnedBeforeSharedAndMapsPresence() {
        val owned =
            RemoteDeviceItem(
                id = "dev-mine",
                displayName = "Studio Mac",
                accessAllowed = true,
                connections = listOf(RemoteDeviceConnectionInfo("host-1", "Studio Host", null)),
                sharedWithMe = false,
            )
        val shared =
            RemoteDeviceItem(
                id = "dev-shared",
                displayName = "Studio Shared",
                accessAllowed = true,
                connections = listOf(RemoteDeviceConnectionInfo("host-2", "Shared Host", null)),
                sharedWithMe = true,
            )
        val state =
            RemoteDeviceDirectoryUiState(
                devices = listOf(shared, owned),
                presenceByHostId =
                    mapOf(
                        "host-1" to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online),
                        "host-2" to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online),
                    ),
            )

        val ready = state.searchCatalog("studio") as SearchRead.Ready
        assertEquals(listOf("dev-mine", "dev-shared"), ready.rows.map { it.id })
        assertEquals(RemoteDeviceHostLiveState.Online, ready.rows[0].presence?.state)
        assertNull(ready.rows[1].presence)
        assertEquals(SearchRefresh.Idle, ready.refresh)
    }

    @Test
    fun computerSearchCatalogReportsLoadingFailedAndAccessLost() {
        assertEquals(
            SearchRead.Loading,
            RemoteDeviceDirectoryUiState(directoryRefreshing = true).searchCatalog("mac"),
        )
        assertEquals(
            SearchRead.Failed,
            RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Transient)
                .searchCatalog("mac"),
        )
        assertEquals(
            SearchRead.AccessLost,
            RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Unavailable)
                .searchCatalog("mac"),
        )
    }

    @Test
    fun realtimeTopicsForComputersAndRunQueueMapToChatChanges() {
        assertEquals(ChatChanges(remoteDevices = true), chatChanges("computerUseHostsChanged"))
        assertEquals(
            ChatChanges(remoteDevices = true, organization = true),
            chatChanges("computerAccessLimitChanged"),
        )
        val queue = chatChanges("runQueueChanged")
        assertEquals(ChatChanges(runQueue = true), queue)
        assertTrue((ChatChanges() + queue!!).runQueue)
    }
}
