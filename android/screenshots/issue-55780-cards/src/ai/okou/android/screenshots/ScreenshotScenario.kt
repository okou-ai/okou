package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.chat.*
import ai.okou.android.connectors.ConnectorModel
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val thread = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val request =
        RemoteDeviceRequest(
            thread,
            "11111111-1111-4111-8111-111111111111",
            "22222222-2222-4222-8222-222222222222",
            "Check the desktop",
            "Continue",
        )
    private val permission = Permission(CONNECTOR_CALENDAR, "Read events")
    private val mail = Permission("gmail", "Read mail")

    private fun block(batch: Boolean) =
        ConversationActionBlock.Connector(
            "/connectors/permissions",
            ConnectorConversationRequest(
                thread,
                null,
                ConnectorConversationAction.Permissions(
                    if (batch) listOf(permission, mail) else listOf(permission),
                    true,
                    PermissionDuration.Hour,
                    batch,
                ),
            ),
        )

    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val policies = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
    private var granted = false
    private var failed = false
    private var sent = false
    private var approvals = 0
    private val approval = CompletableDeferred<Unit>()
    private var directoryGate: CompletableDeferred<Unit>? = null
    private var desktop = "Office desktop"
    private val remote =
        object : RemoteDeviceActionService {
            override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory {
                directoryGate?.await()
                return RemoteDeviceDirectory(
                    listOf(
                        RemoteDeviceDirectoryDevicesItem(
                            request.deviceId,
                            desktop,
                            granted,
                            null,
                            emptyList(),
                        ),
                    ),
                )
            }

            override suspend fun approveRemoteDevice(threadId: String, deviceId: String): Nothing {
                check(++approvals == 1)
                approval.await()
                throw ApiFailure.Network(IOException("Missing grant response"))
            }
        }
    private val composer =
        object : ChatComposerService by TestChatComposerService() {
            override suspend fun sendInput(
                request: ai.okou.android.api.generated.SendRequestVariant1,
            ): Nothing = error("Unexpected follow-up")

            override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
                if (failed) throw ApiFailure.IncompatibleResponse()
                return InputObservation(threadId, eventId, TextDisposition.Queued.takeIf { sent })
            }
        }

    private fun text(value: String) =
        navigation.await(By.pkg(app.packageName).text(value)) { it.isEnabled }

    private fun action(value: String) =
        navigation.await(By.pkg(app.packageName).text(value)) { label ->
            // Compose can expose an enabled label inside a disabled button during a read.
            val target = generateSequence(label) { it.parent }.firstOrNull { it.isClickable }
            target != null &&
                target.isEnabled &&
                target.visibleBounds.height() >= (48 * app.resources.displayMetrics.density).toInt()
        }

    private fun overrideFor(key: String) =
        device
            .executeShellCommand("wm $key")
            .lineSequence()
            .firstOrNull { it.startsWith("Override") }
            ?.substringAfter(": ")
            ?.trim()

    @Test fun visibleChanges() = capture("cards", false, true, true)

    @Test fun deviceLarge() = capture("device", true, true, false)

    @Test fun permissionsLarge() = capture("permissions", true, false, true)

    @Test fun resumeAfterUncertainApproval() = capture("resume", false, true, false)

    @Test fun updateDuringApproval() = capture("overlap", false, true, false)

    @Test fun partialBatch() = capture("partial", false, false, true)

    private fun capture(
        name: String,
        large: Boolean,
        deviceCard: Boolean,
        permissionCard: Boolean,
    ) {
        val size = overrideFor("size")
        val density = overrideFor("density")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val uiMode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val night = uiMode.nightMode
        val problems = mutableListOf<Throwable>()
        val fixture = ConnectorApiFixture()
        val partial = name == "partial"
        val block = block(partial)
        fixture.firewallCatalogNamesForSlug = {
            listOf(if (it == mail.slug) mail.name else permission.name)
        }
        if (partial) {
            fixture.authorizeGmail()
            fixture.firewallWriteStatusForSlug = { if (it == mail.slug) 503 else null }
        }
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            if (large) {
                device.executeShellCommand("wm size 320x760")
                device.executeShellCommand("wm density 160")
            }
            val scale = if (large) 2f else 1f
            device.executeShellCommand("settings put system font_scale $scale")
            uiMode.nightMode =
                if (large) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            scenario = ActivityScenario.launch(MainActivity::class.java)
            scenario.onActivity { activity ->
                val configuration = activity.resources.configuration
                check(configuration.fontScale == scale)
                check(
                    (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                        if (large) Configuration.UI_MODE_NIGHT_YES
                        else Configuration.UI_MODE_NIGHT_NO,
                )
                if (large) check(configuration.screenWidthDp == 320)
                activity.setContent {
                    val devices = viewModel {
                        RemoteDeviceActionModel(remote, composer, changes, {}, { throw it })
                    }
                    val auth = viewModel { ConnectorModel(fixture.service, { true }) { throw it } }
                    val connectors = viewModel {
                        ConnectorConversationModel(
                            fixture.service,
                            composer,
                            auth,
                            {},
                            { throw it },
                            invalidations = policies,
                        )
                    }
                    CompositionLocalProvider(
                        LocalRemoteDeviceActions provides devices,
                        LocalConnectorConversation provides connectors,
                    ) {
                        OkouTheme(dark = large) {
                            Surface(Modifier.fillMaxSize()) {
                                Column(
                                    Modifier.safeDrawingPadding()
                                        .verticalScroll(rememberScrollState())
                                        .padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    if (permissionCard)
                                        ConnectorConversationCard(
                                            block,
                                            "fixture",
                                            "fixture",
                                            null,
                                            Modifier,
                                        )
                                    if (deviceCard) RemoteDeviceApprovalCard(request)
                                }
                            }
                        }
                    }
                }
            }
            if (deviceCard) action("Allow for 1 hour")
            if (partial) {
                action("Review").click()
                action("Allow").click()
                text("Couldn’t save the request.")
                ScreenshotCapture.capture("partial.png")
                fixture.setFirewallGrant(mail.slug, mail.name, "allow")
                scenario.onActivity {
                    check(policies.tryEmit(ChatChanges(connectorPermissions = true)))
                }
                text("Close")
                fixture.setFirewallGrant(permission.slug, permission.name, "deny")
                scenario.onActivity {
                    check(policies.tryEmit(ChatChanges(connectorPermissions = true)))
                }
                text("Currently denied")
                action("Access duration").click()
                action("7 days").click()
                action("Allow")
                text("7 days")
                ScreenshotCapture.capture("new-duration.png")
                check(fixture.firewallWrites.size == 2)
            } else if (permissionCard) {
                action("Review").click()
                action("Allow").click()
                text("Request saved")
                if (!large) ScreenshotCapture.capture("saved.png")
            }
            if (name == "resume") {
                approval.complete(Unit)
                action("Allow for 1 hour").click()
                text("Couldn’t confirm access. Ask for a new request.")
                ScreenshotCapture.capture("unconfirmed.png")
                scenario.moveToState(Lifecycle.State.STARTED)
                val gate = CompletableDeferred<Unit>()
                scenario.onActivity {
                    directoryGate = gate
                    granted = true
                    sent = true
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { gate.complete(Unit) }
                text("Follow-up sent")
                check(approvals == 1)
                ScreenshotCapture.capture("resumed.png")
            } else if (name == "overlap") {
                action("Allow for 1 hour").click()
                text("Allowing access…")
                scenario.onActivity {
                    granted = true
                    sent = true
                    desktop = "Studio desktop"
                    check(changes.tryEmit(Unit))
                }
                text("Studio desktop")
                text("Allowing access…")
                ScreenshotCapture.capture("pending.png")
                scenario.onActivity { approval.complete(Unit) }
                text("Follow-up sent")
                check(approvals == 1)
                ScreenshotCapture.capture("settled.png")
            } else if (deviceCard) {
                scenario.onActivity {
                    granted = true
                    check(changes.tryEmit(Unit))
                }
                text("Continue")
                if (!large) {
                    scenario.onActivity {
                        failed = true
                        check(changes.tryEmit(Unit))
                    }
                    text("Couldn’t check this request.")
                    ScreenshotCapture.capture("failure.png")
                }
                scenario.onActivity {
                    failed = false
                    sent = true
                    check(changes.tryEmit(Unit))
                }
                text("Follow-up sent")
                if (large) ScreenshotCapture.capture("sent-large.png")
            }
            if (permissionCard && !partial) {
                fixture.setFirewallGrant(permission.slug, permission.name, "deny")
                scenario.onActivity {
                    check(policies.tryEmit(ChatChanges(connectorSlugs = setOf(permission.slug))))
                }
                action("Review")
                if (!large) ScreenshotCapture.capture("updated.png")
                action("Review").click()
                text("Currently denied")
                action("Allow")
                ScreenshotCapture.capture(if (large) "review-large.png" else "review.png")
                check(fixture.firewallWrites.size == 1)
            }
        } catch (failure: Throwable) {
            problems += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage().openOutputFile("$name.xml").use { device.dumpWindowHierarchy(it) }
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            listOf<() -> Unit>(
                    { scenario?.close() },
                    { directoryGate?.cancel() },
                    { approval.cancel() },
                    fixture::close,
                    { uiMode.nightMode = night },
                    { device.executeShellCommand("wm size " + (size ?: "reset")) },
                    { device.executeShellCommand("wm density " + (density ?: "reset")) },
                    {
                        device.executeShellCommand(
                            if (font.toFloatOrNull() == null) "settings delete system font_scale"
                            else "settings put system font_scale $font",
                        )
                    },
                    { instrumentation.uiAutomation.dropShellPermissionIdentity() },
                )
                .forEach { cleanup -> runCatching(cleanup).exceptionOrNull()?.let(problems::add) }
        }
        MultipleFailureException.assertEmpty(problems)
    }
}
