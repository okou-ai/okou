package ai.okou.android.auth

import ai.okou.android.StubDirectoryService
import ai.okou.android.api.expectFailure
import ai.okou.android.chat.isRetired
import ai.okou.android.runStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceComputersTest : SessionModelTestFixture() {
    @Test
    fun replacementRestoresTitlesOnlyFromItsOwnComputerLease() =
        check(
            memberAuth(),
            configure = {
                it.remoteDeviceDirectory =
                    StubDirectoryService(listHandler = { awaitCancellation() })
            },
        ) { session, _ ->
            runCurrent()
            suspend fun openDirectory(workspace: String, title: String) {
                val snapshot =
                    Json.parseToJsonElement(
                        """{"userId":"user-a","orgId":"$workspace","reset":true,"throughSeq":1,
                           "more":false,"deletes":[],"upserts":[{"id":"desktop","displayName":"$title",
                           "hostKind":"desktop","appVersion":"2","osVersion":"macOS","supportedCapabilities":[]}]}""",
                    )
                checkNotNull(session.workspaceCache)
                    .computerDirectory
                    .write(JsonElement.serializer(), snapshot)
                val directory = checkNotNull(session.readyWorkspace().computers)
                runStep { directory.setOpen(true) }
                val state = directory.uiState.value
                assertEquals(title, state.savedComputers.single().displayName)
                assertTrue(state.directoryRefreshing)
                assertNull(state.devices)
            }
            openDirectory("org-a", "Studio")
            val previous = checkNotNull(session.readyWorkspace().computers)
            val lease = checkNotNull(session.workspaceCache)
            runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
            assertTrue(lease.isRetired)
            expectFailure<CancellationException> { previous.listForMentions() }
            assertNull(
                checkNotNull(session.workspaceCache)
                    .computerDirectory
                    .read(JsonElement.serializer()),
            )
            openDirectory("org-b", "Office")
        }
}
