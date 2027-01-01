package ai.okou.android

import ai.okou.android.StubDirectoryService as DirectoryStub
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.chat.*
import ai.okou.android.entry.*
import ai.okou.android.remotedevices.*
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.*

private fun buildModel(service: RemoteDeviceDirectoryService, saved: SavedComputers? = null) =
    RemoteDeviceDirectoryModel(
        service = service,
        savedComputers = saved,
        authorized = {
            true
        }, // Compose drives the feedback delay. Host execution time must not consume it.
        snapshotClock = TestTimeSource(),
        onSessionFailure = {},
    )

@Composable
private fun ComputersHub(
    model: RemoteDeviceDirectoryModel,
    selected: String? = null,
    dark: Boolean = false,
    listWidth: Int? = null,
    newChat: (suspend (String, String) -> Boolean)? = null,
) =
    OkouTheme(dark) {
        WorkspaceHubStandalone(
            initialType = WorkspaceSearchType.Computers,
            listWidth = listWidth,
            computers = model,
            initialComputerId = selected,
            onNewComputerChat = newChat,
            currentUserId = "user-1",
        )
    }

@Config(qualifiers = "en-rUS-w412dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceComputerAccessFocusTest : ActivityComposeFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun bothPanesShowTheSavedPolicyAndAllowRevocationBeforeRefresh() {
        val refresh = SuspendGate()
        var holdDirectory = false
        val service =
            DirectoryStub(
                listHandler = {
                    if (holdDirectory) {
                        refresh.hold()
                        throw httpError(400)
                    }
                    listOf(ownedDevice())
                },
            )
        val model = buildModel(service)
        compose.setContent { ComputersHub(model, selected = "dev-owned", listWidth = 344) }
        val access = tag("computer-agent-access-row")
        completeOnExit(refresh.release) {
            access.scrollAndClick()
            text("Allow for 1 hour").performClick()
            compose.runOnIdle { holdDirectory = true }
            tag("computer-access-confirm").clickAndSettle()
            access.performScrollTo().assertIsEnabled().assertTextContains("Saved, syncing…")
            text("Agent access · Saved, syncing…").assertIsDisplayed()

            access.performClick()
            text("Stop access and ask every time").clickAndSettle()
            assertEquals(RemoteDevicePolicyChoice.Ask, service.accessCalls.last())
            refresh.release.signalAndAwait {
                access.assertIsEnabled().assertTextContains("Saved, access unconfirmed")
                text("Agent access · Saved, access unconfirmed").assertIsDisplayed()
            }
        }
    }

    @Test
    @KeyboardInput
    fun accessReviewReturnsToTheChosenDurationBeforeLeavingTheSheet() {
        val model = buildModel(DirectoryStub())
        compose.setContent { ComputersHub(model, selected = "dev-owned") }
        val access = tag("computer-agent-access-row")
        access.scrollAndClick()
        text("Allow for 24 hours").performClick()
        text("Block access").assertDoesNotExist()
        node(hasContentDescription("Back") and hasAnyAncestor(isDialog())).performClick()
        text("Allow for 24 hours").assertIsFocused()

        text("Allow for 1 hour").performClick()
        text("Choose a different duration").performClick()
        text("Allow for 1 hour").assertIsFocused()
        pressDialogBack()
        tag("computer-access-sheet").assertDoesNotExist()
        access.assertIsFocused()
    }
}

@Config(qualifiers = "en-rUS-w412dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceComputersModalsScreenTest : ActivityFileFixture() {
    private fun openSetup(service: DirectoryStub, action: String, largeText: Boolean = false) {
        val model = buildModel(service)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides if (largeText) Density(density.density, 2f) else density,
            ) {
                ComputersHub(model, dark = largeText)
            }
        }
        tag("computers-directory").performScrollToNode(hasText(action))
        text(action).performClick()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun existingComputerAllowsSetupAndRestoresKeyboardFocusToConnect() {
        openSetup(DirectoryStub(), "Connect")
        text("Check connection").assertIsDisplayed()
        text("Close").clickAndExpect { text("Connect").assertIsFocused() }
    }

    private fun attachDetail(model: RemoteDeviceDirectoryModel) {
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent { ComputersHub(model, selected = "dev-owned") }
        }
    }

    @Test
    fun confirmedDeleteKeepsOnlyOtherTitlesOnReopenBeforeSync() {
        val storageLock = Mutex()
        val cache =
            WorkspaceSnapshot(
                AuthorizedSnapshotFile(temporary.root, "computers.json", "computers", "member") {},
                Dispatchers.IO,
                storageLock,
            )
        val snapshot =
            Json.parseToJsonElement(
                """{"userId":"user","orgId":"org","reset":true,"throughSeq":7,
                   "more":false,"deletes":[],"upserts":[
                   {"id":"dev-owned","displayName":"Mac Studio","hostKind":"desktop",
                    "appVersion":"2","osVersion":"macOS","supportedCapabilities":[]},
                   {"id":"other","displayName":"Office","hostKind":"desktop",
                    "appVersion":"2","osVersion":"macOS","supportedCapabilities":[]}]}""",
            )
        runBlocking { cache.write(JsonElement.serializer(), snapshot) }
        val model = buildModel(DirectoryStub(), SavedComputers("user", "org", cache))
        val reopened =
            buildModel(
                DirectoryStub(listHandler = { awaitCancellation() }),
                SavedComputers("user", "org", cache),
            )
        try {
            attachDetail(model)
            clickThrough(awaitTagNode("computer-manage"), text("Delete computer"))
            text("Delete Mac Studio?").assertExists()
            check(storageLock.tryLock())
            try {
                text("Delete").performClick()
                text("Deleting…").assertIsNotEnabled()
                text("Delete Mac Studio?").assertIsDisplayed()
            } finally {
                storageLock.unlock()
            }
            waitIdle {
                val state = model.uiState.value
                state.devices?.isEmpty() == true && state.pendingDeleteDeviceIds.isEmpty()
            }
            assertEquals(
                listOf("Office"),
                model.uiState.value.savedComputers.map { it.displayName },
            )
            compose.runOnIdle { reopened.setOpen(true) }
            waitIdle { reopened.uiState.value.savedComputers.isNotEmpty() }
            assertEquals(
                listOf("Office"),
                reopened.uiState.value.savedComputers.map { it.displayName },
            )
        } finally {
            model.viewModelScope.cancel()
            reopened.viewModelScope.cancel()
        }
    }

    @Test
    fun recreatingDuringRenameKeepsTheDraftAndReceivesThePendingSaveFailure() {
        val reply = CompletableDeferred<String>()
        val writes = mutableListOf<String>()
        val directoryStub =
            DirectoryStub(
                renameHandler = { _, name ->
                    writes += name
                    reply.await()
                },
            )
        val model = buildModel(directoryStub)
        attachDetail(model)
        clickThrough(tag("computer-manage"), text("Rename computer"))
        val input = tag("computer-rename-input")
        val save = text("Save")
        val limitName = "a".repeat(119) + "🚀"
        input.replaceTextAndExpect("\uFEFFMac Studio ") { save.assertIsNotEnabled() }
        input.replaceTextAndExpect("\uFEFF") { save.assertIsNotEnabled() }
        input.performImeAction()
        input.replaceTextAndExpect(limitName + "x") { save.assertIsNotEnabled() }
        input.performImeAction()
        input.replaceTextAndExpect("\uFEFF$limitName ") { save.assertIsEnabled() }
        input.performImeAction()
        text("Saving…").assertIsNotEnabled()
        input.performTextReplacement("Newer Mac")
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        input.assertTextContains("Newer Mac")
        reply.completeExceptionally(httpError(500, message = "failure"))
        assertDisplayed("Couldn’t save. Your changes are kept.")
        input.assertTextContains("Newer Mac")
        assertEquals(listOf(limitName), writes)
    }

    @Test
    fun unavailableDirectoryShowsPunctuatedNotice() {
        val directoryStub =
            DirectoryStub(
                listHandler = { throw httpError(403, "FORBIDDEN", message = "denied") },
            )
        val model = buildModel(directoryStub)
        compose.setContent { ComputersHub(model) }
        compose.waitForIdle()

        assertDisplayed("Couldn’t load computers.")
    }
}
