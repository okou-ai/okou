package ai.okou.android

import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo as ConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.computerRowKey
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w900dp-h900dp")
internal class WorkspaceComputersSessionContinuityTest : WorkspaceComputersScreenFixture() {
    private class HeldConnectDispatcher : Dispatcher() {
        private val calls = AtomicInteger(0)
        private val arrivals = ConcurrentHashMap<Int, CountDownLatch>()
        private val release = CountDownLatch(1)

        override fun dispatch(request: RecordedRequest): MockResponse {
            val number = calls.incrementAndGet()
            arrivals.computeIfAbsent(number) { CountDownLatch(1) }.countDown()
            release.await(10, TimeUnit.SECONDS)
            return errorResponse("UNAVAILABLE", "Temporary disconnect", 503)
        }

        fun awaitCall(number: Int) {
            assertTrue(
                "Expected connect request #$number within 5 seconds",
                arrivals.computeIfAbsent(number) { CountDownLatch(1) }.await(5, TimeUnit.SECONDS),
            )
        }

        fun releaseAll() {
            release.countDown()
        }
    }

    private fun interactiveDevice(
        id: String = "dev-target",
        name: String = "Mac Target",
    ): RemoteDeviceItem =
        ownedDevice()
            .copy(
                id = id,
                displayName = name,
                supportsTunnelV3 = true,
                serviceSessions = true,
                connections =
                    listOf(
                        ConnectionInfo(
                            "$id-desktop",
                            "$name Desktop",
                            null,
                            supportsRemoteDesktop = true,
                        ),
                        ConnectionInfo(
                            "$id-terminal",
                            "$name Terminal",
                            null,
                            supportsTerminal = true,
                        ),
                    ),
            )

    private fun mountContinuityHub(
        computers: RemoteDeviceDirectoryModel,
        listWidth: () -> Int?,
        dark: () -> Boolean = { false },
        initialComputerId: String? = null,
    ) = compose.setContent {
        OkouTheme(dark()) {
            WorkspaceHubStandalone(
                initialType = WorkspaceSearchType.Computers,
                listWidth = listWidth(),
                computers = computers,
                initialComputerId = initialComputerId,
                currentUserId = "user-1",
            )
        }
    }

    @Test
    fun catalogSessionSurvivesWideToCompactAndBackWhileAnotherComputerIsSelected() {
        val dispatcher = HeldConnectDispatcher()
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            val target = interactiveDevice(id = "dev-target", name = "Mac Target")
            val other = ownedDevice().copy(id = "dev-other", displayName = "Mac Other")
            val service =
                StubDirectoryService(
                    devices = listOf(target, other),
                    sessions = canonicalSessionAccess(transport),
                )
            val model = buildModel(service)
            val listWidth = mutableStateOf<Int?>(344)
            val dark = mutableStateOf(false)
            try {
                mountContinuityHub(
                    computers = model,
                    listWidth = { listWidth.value },
                    dark = { dark.value },
                    initialComputerId = other.id,
                )
                compose.waitForIdle()
                tag("computer-detail").assertIsDisplayed()
                scrollDirectory(hasText("Desktop"))

                text("Desktop").assertDisplayedAndEnabled().performClick()
                dispatcher.awaitCall(1)
                waitMainIdle("active catalog session dialog", 5_000) {
                    hasAny(hasText("Mac Target") and hasAnyAncestor(isDialog()))
                }
                assertDisplayed(dialogText("Mac Target"), dialogText("Connecting…"))

                // Cross 840dp wide -> compact (hiding the list pane behind Mac Other detail),
                // flip dark mode, then return compact -> wide: the session stays live.
                onIdle { listWidth.value = null }
                compose.waitForIdle()
                onIdle { dark.value = true }
                compose.waitForIdle()
                onIdle { listWidth.value = 344 }
                compose.waitForIdle()

                assertDisplayed(dialogText("Mac Target"), dialogText("Connecting…"))
                text("Reconnect").assertDoesNotExist()
                assertEquals(1, server.requestCount)
                assertEquals(1, service.reverifyCalls)

                val dialogBack = node(hasContentDescription("Back") and hasAnyAncestor(isDialog()))
                dialogBack.clickAndExpect { dialogText("Mac Target").assertDoesNotExist() }
            } finally {
                dispatcher.releaseAll()
                compose.runOnUiThread { model.closeSession() }
            }
        }
    }

    @Test
    fun detailSessionSurvivesCompactWideResizeAndPendingDetailMutation() {
        val dispatcher = HeldConnectDispatcher()
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            var currentName = "Mac Target"
            val renameGate = CompletableDeferred<Unit>()
            val baseTarget = interactiveDevice(id = "dev-target", name = currentName)
            val other = ownedDevice().copy(id = "dev-other", displayName = "Mac Other")
            val service =
                StubDirectoryService(
                    listHandler = { listOf(baseTarget.copy(displayName = currentName), other) },
                    renameHandler = { _, nextName ->
                        renameGate.await()
                        currentName = nextName
                        nextName
                    },
                    sessions = canonicalSessionAccess(transport),
                )
            val model = buildModel(service)
            val listWidth = mutableStateOf<Int?>(null)
            try {
                mountContinuityHub(
                    computers = model,
                    listWidth = { listWidth.value },
                    initialComputerId = baseTarget.id,
                )
                tag("computer-detail").assertIsDisplayed()

                text("Terminal").assertDisplayedAndEnabled().performClick()
                dispatcher.awaitCall(1)
                waitMainIdle("active detail session dialog", 5_000) {
                    hasAny(hasText("Mac Target") and hasAnyAncestor(isDialog()))
                }
                assertDisplayed(dialogText("Mac Target"), dialogText("Connecting…"))

                // Cross 840dp compact -> wide -> compact while Detail session is active.
                onIdle { listWidth.value = 344 }
                compose.waitForIdle()
                onIdle { listWidth.value = null }
                compose.waitForIdle()

                assertDisplayed(dialogText("Mac Target"), dialogText("Connecting…"))
                assertEquals(1, server.requestCount)
                assertEquals(1, service.reverifyCalls)

                // Transient changing flags in ComputerDetailHost must not close the active session.
                onIdle { model.renameDevice(baseTarget.id, "Mac Target Pro") }
                waitMainIdle("pending rename mutation", 5_000) {
                    baseTarget.id in model.uiState.value.pendingRenameDeviceIds
                }
                assertDisplayed(dialogText("Mac Target"), dialogText("Connecting…"))

                renameGate.complete(Unit)
                waitMainIdle("completed rename mutation", 5_000) {
                    baseTarget.id !in model.uiState.value.pendingRenameDeviceIds
                }
                assertDisplayed(dialogText("Mac Target Pro"), dialogText("Connecting…"))
                text("Reconnect").assertDoesNotExist()
                assertEquals(1, server.requestCount)
                assertEquals(1, service.reverifyCalls)
            } finally {
                renameGate.complete(Unit)
                dispatcher.releaseAll()
                compose.runOnUiThread { model.closeSession() }
            }
        }
    }

    @Test
    fun genuinePauseInterruptsHoistedSessionAndReconnectReverifies() {
        val dispatcher = HeldConnectDispatcher()
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            val target = interactiveDevice(id = "dev-target", name = "Mac Target")
            val service =
                StubDirectoryService(
                    devices = listOf(target),
                    sessions = canonicalSessionAccess(transport),
                )
            val model = buildModel(service)
            val listWidth = mutableStateOf<Int?>(null)
            try {
                mountContinuityHub(
                    computers = model,
                    listWidth = { listWidth.value },
                    initialComputerId = target.id,
                )
                text("Desktop").assertDisplayedAndEnabled().performClick()
                dispatcher.awaitCall(1)
                waitMainIdle("active session before pause", 5_000) {
                    hasAny(hasText("Connecting…") and hasAnyAncestor(isDialog()))
                }

                compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)

                waitMainIdle("disconnected recovery after pause", 5_000) {
                    hasAny(hasText("Reconnect") and hasAnyAncestor(isDialog()))
                }
                assertDisplayed(dialogText("Disconnected"), dialogText("Reconnect"))

                dialogText("Reconnect").performClick()
                dispatcher.awaitCall(2)
                assertEquals(2, service.reverifyCalls)
                assertEquals(2, server.requestCount)
            } finally {
                dispatcher.releaseAll()
                compose.runOnUiThread { model.closeSession() }
            }
        }
    }

    @Test
    fun switchingDetailOrLeavingComputersRetiresActiveAndRecoveryHoistedViewers() {
        val dispatcher = HeldConnectDispatcher()
        withMockApiTransport(dispatcher = dispatcher) { _, transport ->
            val target = interactiveDevice(id = "dev-target", name = "Mac Target")
            val other = ownedDevice().copy(id = "dev-other", displayName = "Mac Other")
            val service =
                StubDirectoryService(
                    devices = listOf(target, other),
                    sessions = canonicalSessionAccess(transport),
                )
            val model = buildModel(service)
            val listWidth = mutableStateOf<Int?>(344)
            try {
                mountContinuityHub(
                    computers = model,
                    listWidth = { listWidth.value },
                    initialComputerId = target.id,
                )
                node(hasText("Desktop") and inTag("computer-detail"))
                    .assertDisplayedAndEnabled()
                    .performClick()
                dispatcher.awaitCall(1)
                waitMainIdle("active detail viewer", 5_000) {
                    hasAny(hasText("Mac Target") and hasAnyAncestor(isDialog()))
                }

                // Switching away from the active detail device retires the hoisted viewer.
                onIdle { model.select(other.id) }
                waitMainIdle("retired detail viewer", 5_000) {
                    !hasAny(hasText("Mac Target") and hasAnyAncestor(isDialog()))
                }
                scrollDirectory(hasTestTag(computerRowKey(other.id)))
                tag(computerRowKey(other.id)).performClick()
                scrollDirectory(hasText("Terminal"))

                // Leaving Computers retires a hoisted viewer even while sitting in Recovery.
                text("Terminal").assertDisplayedAndEnabled().performClick()
                dispatcher.awaitCall(2)
                waitMainIdle("active catalog viewer", 5_000) {
                    hasAny(hasText("Mac Target") and hasAnyAncestor(isDialog()))
                }
                compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                waitMainIdle("recovery catalog viewer", 5_000) {
                    hasAny(hasText("Reconnect") and hasAnyAncestor(isDialog()))
                }

                onIdle { model.setOpen(open = false) }
                waitMainIdle("retired recovery viewer", 5_000) {
                    !hasAny(hasText("Reconnect") and hasAnyAncestor(isDialog()))
                }
                assertMissing(dialogText("Reconnect"), dialogText("Mac Target"))
            } finally {
                dispatcher.releaseAll()
                compose.runOnUiThread { model.closeSession() }
            }
        }
    }
}
