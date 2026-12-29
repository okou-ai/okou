package ai.okou.android

import ai.okou.android.StubDirectoryService as DirectoryStub
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.entry.*
import ai.okou.android.remotedevices.*
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState as HostState
import ai.okou.android.state.ComputersDirectoryScope
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.*

private fun buildModel(service: RemoteDeviceDirectoryService) =
    RemoteDeviceDirectoryModel(
        service = service,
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
    limit: Int? = null,
    listWidth: Int? = null,
    newChat: (suspend (String, String) -> Boolean)? = null,
) =
    OkouTheme(dark) {
        WorkspaceHubStandalone(
            initialType = WorkspaceSearchType.Computers,
            listWidth = listWidth,
            computers = model,
            initialComputerId = selected,
            computerLimit = limit,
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

    private fun SemanticsNodeInteraction.confirmAccess(verification: SuspendGate) {
        scrollAndClick()
        text("Allow for 1 hour").performClick()
        tag("computer-access-confirm").performClick()
        tag("computer-access-sheet").assertDoesNotExist()
        assertIsNotEnabled()
        assertTrue(verification.started.isCompleted)
    }

    @Test
    @KeyboardInput
    fun accessWriteReturnsFocusWhenEnabledUnlessTheUserHasMovedOn() {
        var verification = SuspendGate()
        val model = buildModel(DirectoryStub(reverifyHandler = { verification.hold() }))
        compose.setContent { ComputersHub(model, selected = "dev-owned") }
        val access = tag("computer-agent-access-row")
        val sharing = tag("computer-sharing-row")

        completeOnExit(verification.release) {
            access.confirmAccess(verification)
            verification.release.signalAndAwait { access.assertIsEnabled().assertIsFocused() }
        }
        verification = SuspendGate()
        completeOnExit(verification.release) {
            access.confirmAccess(verification)
            sharing.performScrollTo().focus().assertIsFocused()
            verification.release.signalAndAwait { access.assertIsEnabled() }
            sharing.assertIsFocused()
        }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun accessReturnsUnlessFocusMovesToSearchAfterDismissal() {
        var verification = SuspendGate()
        val model = buildModel(DirectoryStub(reverifyHandler = { verification.hold() }))
        compose.setContent { ComputersHub(model, selected = "dev-owned", listWidth = 344) }
        val access = tag("computer-agent-access-row")
        val search = tag("chat_search_query")
        // Activate the row without transferring keyboard focus away from search.
        search.focus().assertIsFocused()
        access.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        tag("computer-access-sheet").assertIsDisplayed()
        search.assertIsFocused()
        pressDialogBack()
        access.assertIsFocused()

        completeOnExit(verification.release) {
            access.confirmAccess(verification)
            search.assertIsNotFocused().focus().assertIsFocused()
            verification.release.signalAndAwait { access.assertIsEnabled() }
            search.assertIsFocused()
        }

        // Moving within an already focused pane does not change its focus group's state.
        verification = SuspendGate()
        moveFromSearchDuringAccessSave(verification, tag("search_type_Computers"))
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun accessSaveKeepsFocusOnClearSearchWhenNoComputersMatch() {
        val verification = SuspendGate()
        val model = buildModel(DirectoryStub(reverifyHandler = { verification.hold() }))
        compose.setContent { ComputersHub(model, selected = "dev-owned", listWidth = 344) }
        tag("chat_search_query").focus().replaceTextAndExpect("no matching computer") {
            awaitLabel("No matching computers").assertIsDisplayed()
        }
        moveFromSearchDuringAccessSave(verification, text("Clear search"))
    }

    private fun moveFromSearchDuringAccessSave(
        verification: SuspendGate,
        destination: SemanticsNodeInteraction,
    ) {
        val access = tag("computer-agent-access-row")
        completeOnExit(verification.release) {
            access.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            text("Allow for 1 hour").performSemanticsAction(SemanticsActions.OnClick)
            tag("computer-access-confirm").performSemanticsAction(SemanticsActions.OnClick)
            tag("computer-access-sheet").assertDoesNotExist()
            access.assertIsNotEnabled()
            assertTrue(verification.started.isCompleted)
            tag("chat_search_query").assertIsFocused()
            destination.assertIsNotFocused().focus().assertIsFocused()
            verification.release.signalAndAwait { access.assertIsEnabled() }
            destination.assertIsFocused()
        }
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
                ComputersHub(model, dark = largeText, limit = 1)
            }
        }
        tag("computers-directory").performScrollToNode(hasText(action))
        text(action).performClick()
    }

    @Test
    fun recreatingTheActivityKeepsTheLinuxSelectionAndTheOriginalConnectionBaseline() {
        var devices = emptyList<RemoteDeviceItem>()
        val model = buildModel(DirectoryStub(listHandler = { devices }))
        fun attach() =
            compose.activityRule.scenario.onActivity { activity ->
                activity.setContent { ComputersHub(model) }
            }
        attach()
        tag("computers-directory").performScrollToNode(hasText("Connect a computer"))
        clickThrough("Connect a computer", "Linux")
        onIdle { devices = listOf(ownedDevice()) }
        compose.activityRule.scenario.recreate()
        attach()
        text("Linux").assertIsSelected()
        text("Check connection").performClick()
        tag("computer-setup-result-dev-owned").assertExists()
    }

    @Test
    fun toolbarBackKeepsOnlineComputerActionsBrightButInertDuringTheSlide() {
        val device =
            ownedDevice().let {
                it.copy(
                    connections = listOf(it.connections.single().copy(supportsTerminal = true)),
                    supportsResources = true,
                    supportsTunnelV3 = true,
                    serviceSessions = true,
                )
            }
        val state =
            RemoteDeviceDirectoryUiState(
                devices = listOf(device),
                presenceByHostId =
                    mapOf(
                        device.connections.single().id to
                            RemoteDeviceHostPresence(HostState.Online, "2026-12-18T12:00:00Z"),
                    ),
            )
        val model = buildModel(DirectoryStub(listOf(device)))
        val showDetail = mutableStateOf(true)
        compose.setOkouContent(dark = true) {
            OkouNavDisplay(
                backStack = if (showDetail.value) listOf(false, true) else listOf(false),
                onBack = { showDetail.value = false },
                pauseOnDrag = true,
            ) { detail ->
                if (detail) {
                    ComputerDetailHost(
                        model = model,
                        state = state,
                        selectedId = device.id,
                        currentUserId = "user-1",
                        wide = false,
                        detailAnnouncements = remember { PaneReadAnnouncements() },
                        onBack = { showDetail.value = false },
                        onDeleted = {},
                        onNewChat = { _, _ -> false },
                    )
                } else Text("Computers")
            }
        }
        val colors =
            listOf("Computer access", "Sharing").associateWith { label ->
                text(label).assertIsEnabled()
                unmergedText(label).textLayoutResult().layoutInput.style.color
            }
        compose.runWithManualClock {
            clickBack()
            advanceAndExpect(64) { text("Computers").assertExists() }
            for ((label, color) in colors) {
                text(label).assertDoesNotExist()
                unmergedText(label).assertTextColor(color)
            }
            unmergedText("Sharing").performTouchInput { click() }
            advance(300)
        }
        assertMissing(unmergedText("Sharing"), tag("computer-sharing-sheet"))
    }

    @Test
    @KeyboardInput
    fun closingSharedComputerUsageReturnsToTheMenuWithoutManagementRights() {
        val device =
            ownedDevice()
                .copy(sharedWithMe = true, supportsResources = true, supportsTunnelV3 = true)
        val model = buildModel(DirectoryStub(listOf(device)))
        compose.setContent { ComputersHub(model, selected = device.id) }
        val menu = tag("computer-manage")
        menu.focus().assertIsFocused().performClick()
        assertMissing("Rename computer", "Delete computer")
        text("System usage").performClick()
        val close = text("Close").assertDisplayedAndEnabled()
        menu.assertIsNotFocused()
        // The async resource check can add Try again and move Close between lookup and tap.
        close.performSemanticsAction(SemanticsActions.OnClick)
        close.assertDoesNotExist()
        menu.assertIsFocused()
    }

    @Test
    fun offlineComputerCanSeedAChatButCannotStartLiveMonitoring() {
        val device = ownedDevice().copy(supportsResources = true, supportsTunnelV3 = true)
        val model = buildModel(DirectoryStub(listOf(device), HostState.Offline))
        var selected: Pair<String, String>? = null
        compose.setContent {
            ComputersHub(model, device.id) { id, name ->
                selected = id to name
                false
            }
        }
        tag("computer-manage").clickAndExpect { text("System usage").assertDoesNotExist() }
        text("New chat").performClick()
        text("Couldn’t open a new chat. Try again.").assertExists()
        onIdle { org.junit.Assert.assertEquals(device.id to device.displayName, selected) }
    }

    @Test
    fun linkedPhoneOffersManagementAndChatShortcut() {
        val phone =
            RemoteDeviceItem(
                id = "phone",
                displayName = "Pixel",
                accessAllowed = false,
                connections = listOf(RemoteDeviceConnectionInfo("host", "Pixel", null)),
                isAndroidHost = true,
            )
        val model = buildModel(DirectoryStub(listOf(phone)))
        var selected: Pair<String, String>? = null
        compose.setContent {
            ComputersHub(model, phone.id) { id, name ->
                selected = id to name
                true
            }
        }
        tag("computer-manage").performClick()
        assertDisplayed("New chat", "Rename computer", "Delete computer")
        text("New chat").performClick()
        onIdle { org.junit.Assert.assertEquals(phone.id to phone.displayName, selected) }
    }

    @Test
    fun firstRegistrationFillingTheLimitOpensOfflineMacHelpAndReturnsToItsRow() {
        var devices = emptyList<RemoteDeviceItem>()
        val directoryStub = DirectoryStub(listHandler = { devices }, presence = HostState.Offline)
        openSetup(directoryStub, "Connect a computer")
        text("Mac").assertIsSelected()
        assertDisplayed("Copy Mac download link", "Mac permissions")
        onIdle { devices = listOf(ownedDevice()) }
        text("Check connection").performClick()
        tag("computer-setup-result-dev-owned")
            .assertTextContains("Offline", substring = true)
            .performClick()
        tag("computer-setup").assertDoesNotExist()
        assertDisplayed(tag("computer-detail"), partialText("Screen Recording and Accessibility"))
        clickBackAndExpect { tag(computerRowKey("dev-owned")).assertIsDisplayed() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    fun linuxSetupOnNarrowScreenKeepsCommandsAndSeparatesFailedAndEmptyChecks() {
        val shared = ownedDevice().copy(sharedWithMe = true)
        var failed = false
        val directoryStub =
            DirectoryStub(
                listHandler = {
                    if (failed) throw httpError(400, message = "Failed")
                    listOf(shared)
                },
            )
        openSetup(directoryStub, "Connect", largeText = true)
        text("Linux").performClick()
        text("curl -fsSL https://node.okou.ai | sh").scrollAndAssertDisplayed()
        text("~/.local/bin/okou-node run").scrollAndAssertDisplayed()
        onIdle { failed = true }
        text("Check connection").performClick()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
        text("Couldn’t check the connection. Try again.")
            .assertIsDisplayed()
            .assertTextColor(colors.onSurfaceVariant)
        text("Linux").assertIsSelected()
        onIdle { failed = false }
        text("Check connection").performClick()
        partialText("No new computer found.").assertIsDisplayed()
        assertMissing("Couldn’t check the connection. Try again.")
        text("~/.local/bin/okou-node install").scrollAndAssertDisplayed()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun fullWorkspaceExplainsTheLimitAndRestoresKeyboardFocusToConnect() {
        openSetup(DirectoryStub(), "Connect")
        partialText("You’ve reached the computer limit").assertIsDisplayed()
        assertMissing("Check connection")
        text("Close").clickAndExpect { text("Connect").assertIsFocused() }
    }

    @Test
    @KeyboardInput
    fun renameDialogShowsInlineErrorClearsOnEditPreservesInFlightEditsAndRestoresFocus() {
        var failFirst = true
        val secondRenameGate = CompletableDeferred<String>()
        var attempts = 0
        val directoryStub =
            DirectoryStub(
                renameHandler = { _, name ->
                    attempts++
                    if (failFirst) {
                        failFirst = false
                        throw ApiFailure.Http(500, null, "boom", null)
                    }
                    if (attempts == 2) secondRenameGate.await() else name
                },
            )
        val model = buildModel(directoryStub)
        compose.setContent { ComputersHub(model, "dev-owned") }
        compose.waitForIdle()
        tag("computer-manage").performClick()
        text("Rename computer").clickAndSettle()
        tag("computer-rename-input").performTextClearance()
        tag("computer-rename-input").performTextInput("Studio Pro")
        text("Save").clickAndSettle()
        // Failure keeps the dialog open with inline supporting text, cleared on next edit.
        tag("computer-rename-input").assertIsDisplayed()
        text("Couldn’t save. Your changes are kept.").assertIsDisplayed()
        tag("computer-rename-input").performTextInput(" 2")
        compose.waitForIdle()
        text("Couldn’t save. Your changes are kept.").assertDoesNotExist()
        // Start a second save, edit the field while it is in flight, and verify the dialog
        // stays
        // open with the newer edit preserved when the save succeeds.
        text("Save").clickAndSettle()
        tag("computer-rename-input").performTextInput(" Draft")
        compose.waitForIdle()
        secondRenameGate.complete("Studio Pro 2")
        compose.expectAfterIdle { tag("computer-rename-input").assertIsDisplayed() }
        tag("computer-rename-input").assertTextContains("Studio Pro 2 Draft")
        // Saving the final edit closes the dialog and restores focus to the menu it came from.
        text("Save").clickAndSettle()
        tag("computer-rename-input").assertDoesNotExist()
        tag("computer-manage").assertIsFocused()
    }

    private fun attachDetail(model: RemoteDeviceDirectoryModel) {
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent { ComputersHub(model, selected = "dev-owned") }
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
    fun recreatingSharingRetainsSelectedMembersAndClosesOnTheOriginalSaveReceipt() {
        val reply = CompletableDeferred<Unit>()
        val writes = mutableListOf<RemoteDeviceSharingAudience>()
        val directoryStub =
            DirectoryStub(
                setSharingHandler = { _, audience ->
                    writes += audience
                    reply.await()
                },
            )
        val model = buildModel(directoryStub)
        attachDetail(model)
        tag("computer-sharing-row").scrollAndClick()
        clickThrough("Selected members", "Alice")
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        text("Alice").assertIsOn()
        text("Save").clickAndExpect { text("Saving…").assertIsNotEnabled() }
        compose.activityRule.scenario.recreate()
        attachDetail(model)
        text("Saving…").assertIsNotEnabled()
        reply.signalAndAwait { tag("computer-sharing-sheet").assertDoesNotExist() }
        assertEquals(listOf(RemoteDeviceSharingAudience.Members(listOf("user-2"))), writes)
    }

    @Test
    fun sharingSeparatesInitialFailureFromCachedRefreshFeedback() {
        val loadFailure = "Couldn’t load members"
        val refreshFailure = "Couldn’t refresh. Showing the last loaded members."
        val alice = WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false)
        var fail = true
        val model =
            buildModel(
                DirectoryStub(
                    orgMembersHandler = {
                        if (fail) throw httpError(400)
                        listOf(alice)
                    },
                ),
            )
        fun resumeWithFailure(failure: Boolean) = onIdle {
            model.foregroundChanged(false)
            fail = failure
            model.foregroundChanged(true)
        }
        compose.setContent { ComputersHub(model, selected = "dev-owned") }
        tag("computer-sharing-row").scrollAndClick()
        text("Selected members").clickAndSettle()
        assertDisplayed(loadFailure)
        assertMissing(refreshFailure)

        resumeWithFailure(false)
        text("Alice").assertDisplayedAndClick()
        resumeWithFailure(true)
        assertDisplayed(refreshFailure)
        assertMissing(loadFailure)
        text("Alice").assertIsOn()

        resumeWithFailure(false)
        assertMissing(refreshFailure)
        text("Alice").assertIsOn()
        resumeWithFailure(true)
        assertDisplayed(refreshFailure)
        text("Cancel").clickAndSettle()
        assertMissing(refreshFailure)
    }

    @Test
    @KeyboardInput
    fun sharingSheetUsesDelayedSkeletonShowsInlineErrorAndRestoresFocus() {
        val membersGate = CompletableDeferred<List<WorkspaceMemberSummary>>()
        var failSave = true
        val directoryStub =
            DirectoryStub(
                orgMembersHandler = { membersGate.await() },
                setSharingHandler = { _, _ ->
                    if (failSave) {
                        failSave = false
                        throw httpError(503, "REVOCATION_PENDING", message = "pending")
                    }
                },
            )
        val model = buildModel(directoryStub)
        compose.setContent { ComputersHub(model, selected = "dev-owned") }
        compose.waitForIdle()
        tag("computer-sharing-row").performScrollTo()
        compose.mainClock.autoAdvance = false
        tag("computer-sharing-row").performClick()
        advanceFrame()
        text("Selected members").performClick()
        advanceFrame()
        advance(150)
        // Before 250ms, no loading skeleton or spinner flashes.
        val skeleton = tag("computer-sharing-members-skeleton")
        skeleton.assertDoesNotExist()
        advance(150)
        compose.mainClock.autoAdvance = true
        skeleton.assertIsDisplayed()
        membersGate.complete(
            listOf(WorkspaceMemberSummary("user-2", "alice@okou.ai", "Alice", null, "", false)),
        )
        compose.waitForIdle()
        text("Alice").assertDisplayedAndClick()
        text("Save").clickAndSettle()
        // Save failure stays inline inside the sheet footer and clears when editing or
        // retrying.
        tag("computer-sharing-sheet").assertIsDisplayed()
        assertDisplayed("Still closing previous access. Try again shortly.")

        text("Workspace").clickAndSettle()
        assertMissing("Still closing previous access. Try again shortly.")

        text("Save").clickAndSettle()
        tag("computer-sharing-sheet").assertDoesNotExist()
        tag("computer-sharing-row").assertIsFocused()
    }

    @Test
    @KeyboardInput
    fun deleteDialogStaysOpenWithInlineStatusOnFailureAndRestoresFocusOnCancel() {
        val directoryStub =
            DirectoryStub(
                deleteHandler = {
                    throw httpError(409, "REVOCATION_PENDING", message = "pending")
                },
            )
        val model = buildModel(directoryStub)
        compose.setContent { ComputersHub(model, selected = "dev-owned") }
        compose.waitForIdle()
        tag("computer-manage").performClick()
        text("Delete computer").clickAndSettle()
        node(hasText("Delete") and hasAnyAncestor(isDialog())).clickAndSettle()
        node(hasText("Delete Mac Studio?") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        val matcher =
            hasText("Still closing previous access. Try again shortly.") and
                hasAnyAncestor(isDialog())
        node(matcher).assertIsDisplayed()

        node(hasText("Cancel") and hasAnyAncestor(isDialog())).clickAndSettle()
        node(hasText("Delete Mac Studio?") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        tag("computer-manage").assertIsFocused()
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

    @Test
    @KeyboardInput
    fun activeCloudChatReturnFocusRestoresRowAndFallsBackWhenChatStopsDuringRefresh() {
        val activeCloudChat = ActiveCloudChat("chat-1", "Deploy build")
        val activeChats =
            mutableStateOf(
                listOf(activeCloudChat, ActiveCloudChat("chat-2", "Run benchmarks")),
            )
        val directoryState =
            mutableStateOf(
                RemoteDeviceDirectoryUiState(
                    devices = listOf(ownedDevice()),
                    directoryRefreshing = true,
                    cloudUsage = CloudComputersUsage(limit = 4, active = 2, available = 2),
                ),
            )
        val returnFocus = DirectoryReturnFocus()
        compose.setOkouContent {
            val position = rememberLazyListState()
            val announcements = remember { PaneReadAnnouncements() }
            val fallbackFocus = remember { FocusRequester() }
            val filterFocus = remember { FocusRequester() }
            ComputersCatalogBody(
                model = null,
                state = directoryState.value,
                scope = ComputersDirectoryScope.All,
                query = "",
                hasPendingInput = false,
                currentUserId = "user-1",
                computerLimit = 5,
                isWorkspaceAdmin = false,
                activeChats = activeChats.value,
                runningIndicator = {},
                position = position,
                announcements = announcements,
                selectedId = null,
                returnFocus = returnFocus,
                fallbackFocus = fallbackFocus,
                filterFocus = filterFocus,
                rowStillPresent = { true },
                workspaceReady = true,
                onClearQuery = {},
                onScope = {},
                onSelectDevice = {},
                onOpenChat = {},
                onManageLimit = { false },
            )
        }
        compose.waitForIdle()
        // Return from chat-1 while a directory refresh is still in flight: focus restores to
        // chat-1.
        updateAndSettle {
            returnFocus.returningFrom(
                activeCloudChatRowKey("chat-1"),
                previousIndex = 4,
                rowOffset = 0,
            )
        }
        tag(activeCloudChatRowKey("chat-1")).assertIsFocused()
        // chat-1 stops running while the refresh finishes: focus transfers to chat-2 instead
        // of getting dropped by a stale activeChats capture on disposal.
        updateAndSettle {
            activeChats.value = listOf(ActiveCloudChat("chat-2", "Run benchmarks"))
            directoryState.value = directoryState.value.copy(directoryRefreshing = false)
        }
        tag(activeCloudChatRowKey("chat-2")).assertIsFocused()
    }

    private fun withComputersApp(
        sessionId: String,
        orgId: String,
        block: (ChatListModel, (WorkspaceAppEntry?) -> Unit) -> Unit,
    ) {

        val app = compose.activity.application as TestOkouApplication
        val identity = WorkspaceIdentity("https://api.okou.ai", "user-1", sessionId, orgId)
        val json = Json { ignoreUnknownKeys = true }
        var deletedEventId: String? = null
        val chatService =
            object : TestChatService() {
                override suspend fun chatEvents(since: Long?): ChatEvents =
                    when {
                        since == null ->
                            json.decodeFromString(
                                """{"events":[${chatEventWire()},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, title = "Project chat")}],"hasMore":false}""",
                            )
                        deletedEventId != null && since < 24L ->
                            json.decodeFromString(
                                """{"events":[${chatEventWire(id = checkNotNull(deletedEventId), seq = 24, thread = CHAT_IN_PROJECT, kind = "deleted", title = "Project chat")}],"hasMore":false}""",
                            )
                        else -> ChatEvents(emptyList(), false)
                    }

                override suspend fun indicators() =
                    Indicators(mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.ACTIVE), emptyMap())

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    deletedEventId = eventId
                }

                override suspend fun historySnapshot(threadId: String) =
                    throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", message = "Not archived")

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    HistoryPage(emptyList(), HistoryCursor(null, 0L), false)

                override suspend fun threadDetail(threadId: String) =
                    ThreadDetail(lastReadAt = null)

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(lastReadAt = CHAT_DATE)
            }
        val cache = ChatCacheStore(app, temporary.newFolder(), Dispatchers.Unconfined)
        val owners = ViewModelStore()
        try {
            try {
                val (chats, history, composer) =
                    compose.runOnUiThread {
                        val (list, history) =
                            owners.workspaceChats(
                                chatService,
                                chatService,
                                owners.openChatCache(cache, identity),
                                identity,
                                { true },
                                { throw it },
                                Dispatchers.Unconfined,
                            )
                        val factory = viewModelFactory {
                            initializer {
                                ChatComposerModel(
                                    TestChatComposerService(),
                                    app.composerJournal,
                                    identity,
                                    { true },
                                    {},
                                    {},
                                )
                            }
                        }
                        val provider = ViewModelProvider(owners, factory)
                        list.activityForegroundChanged(true)
                        Triple(list, history, provider[ChatComposerModel::class.java])
                    }
                val computers = buildModel(DirectoryStub())
                val pendingAppEntry = mutableStateOf<WorkspaceAppEntry?>(null)
                compose.setOkouContent {
                    OkouApp(
                        models =
                            OkouAppModels(
                                identity = identity,
                                chats = chats,
                                authorizedHistory = history,
                                composer = composer,
                                computers = computers,
                            ),
                        host = OkouAppHost(settingsContent = { _, _, _, _, _, _ -> }),
                        config =
                            OkouAppConfig(
                                sessionStage = SessionStage.Ready,
                                actionOrgId = identity.workspaceId,
                                actionUserId = identity.userId,
                                pendingAppEntry = pendingAppEntry.value,
                            ),
                    )
                }
                compose.waitUntil(timeoutMillis = 5_000) {
                    chats.uiState.value.threads.isNotEmpty() &&
                        chats.uiState.value.indicators != null
                }
                compose.waitForIdle()
                block(chats) { entry -> onIdle { pendingAppEntry.value = entry } }
            } finally {
                compose.runOnUiThread { owners.clear() }
            }
        } finally {
            runBlocking { cache.close() }
        }
    }

    @Test
    @KeyboardInput
    fun activeCloudChatOpenAndBackRestoresFocusViaOkouAppAndUnrelatedEntryClearsReturnKey() =
        withComputersApp("session-computers-modals", "org-computers-modals") { _, setPendingEntry ->
            // Open Search -> Computers -> active cloud chat -> Back restores focus to row.
            tag("workspace_search_entry").clickAndSettle()
            tag("search_type_Computers").scrollAndClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                hasAny(hasTestTag(activeCloudChatRowKey(CHAT_PERSONAL)))
            }
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).clickAndSettle()
            clickBackAndExpect { compose.waitForIdle() }
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).assertDisplayedAndFocused()
            // Opening the active cloud chat then navigating to an unrelated new chat
            // clears the Computers return chat key instead of replaying stale focus later.
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).clickAndSettle()
            val inbox = AppEntryInbox()
            val request = AppEntryRequest(action = AppEntryAction.NewChat)
            inbox.submit(request)
            setPendingEntry(WorkspaceAppEntry(request, inbox))
            compose.waitForIdle()
            setPendingEntry(null)
            clickBackAndExpect { compose.waitForIdle() }
            tag("workspace_search_entry").assertIsDisplayed().clickAndSettle()
            tag("search_type_Computers").performScrollTo().clickAndSettle()
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).assertIsDisplayed().assertIsNotFocused()
        }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w900dp-h900dp")
    fun wideOpenComputersSearchDoesNotStealFocusWhenUnrelatedChatIsDeleted() =
        withComputersApp("session-computers-wide", "org-computers-wide") { chats, _ ->
            // Open an unrelated regular chat on the right pane, then open Search -> Computers
            // on the left pane.
            text("Project chat").clickAndSettle()
            tag("workspace_search_entry").clickAndSettle()
            tag("search_type_Computers").scrollAndClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                hasAny(hasTestTag(computerRowKey("dev-owned")))
            }
            compose.waitForIdle()
            // Deleting the unrelated right-pane chat triggers returnToList() while Search is
            // already Open on Computers; it must not hijack focus onto Computers rows.
            onIdle { chats.performRowAction(CHAT_IN_PROJECT, ChatRowAction.Delete) }
            compose.waitUntil(timeoutMillis = 5_000) {
                chats.uiState.value.threads.none { it.id == CHAT_IN_PROJECT }
            }
            compose.waitForIdle()
            tag(activeCloudChatRowKey(CHAT_PERSONAL)).assertIsDisplayed().assertIsNotFocused()
            tag(computerRowKey("dev-owned")).assertIsNotFocused()
        }
}
