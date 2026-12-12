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
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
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
    private val block =
        ConversationActionBlock.Connector(
            "/connectors/permissions",
            ConnectorConversationRequest(
                thread,
                null,
                ConnectorConversationAction.Permissions(
                    listOf(permission),
                    true,
                    PermissionDuration.Hour,
                    false,
                ),
            ),
        )
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val policies = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
    private var granted = false
    private var failed = false
    private var sent = false
    private val remote =
        object : RemoteDeviceActionService {
            override suspend fun remoteDeviceDirectory() =
                RemoteDeviceDirectory(
                    listOf(
                        RemoteDeviceDirectoryDevicesItem(
                            request.deviceId,
                            "Office desktop",
                            granted,
                            null,
                            emptyList(),
                        ),
                    ),
                )

            override suspend fun approveRemoteDevice(threadId: String, deviceId: String): Nothing =
                error("Unexpected grant")
        }
    private val composer =
        object : ChatComposerService by TestChatComposerService() {
            override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
                if (failed) throw ApiFailure.IncompatibleResponse()
                return InputObservation(threadId, eventId, TextDisposition.Queued.takeIf { sent })
            }
        }

    private fun text(value: String) =
        navigation.await(By.pkg(app.packageName).text(value)) { it.isEnabled }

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
        fixture.firewallCatalogNamesForSlug = { listOf(permission.name) }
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
            if (deviceCard) text("Allow for 1 hour")
            if (permissionCard) {
                text("Review").click()
                text("Allow").click()
                text("Request saved")
                if (!large) ScreenshotCapture.capture("saved.png")
            }
            if (deviceCard) {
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
            if (permissionCard) {
                fixture.setFirewallGrant(permission.slug, permission.name, "deny")
                scenario.onActivity {
                    check(policies.tryEmit(ChatChanges(connectorSlugs = setOf(permission.slug))))
                }
                text("Review")
                if (!large) ScreenshotCapture.capture("updated.png")
                text("Review").click()
                text("Currently denied")
                text("Allow")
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
