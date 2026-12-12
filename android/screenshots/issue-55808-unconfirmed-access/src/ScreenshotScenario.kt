package ai.okou.android.screenshots

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactLinkControls
import ai.okou.android.artifacts.ArtifactLinkSource
import ai.okou.android.connectors.ConnectorFirewallChoice
import ai.okou.android.connectors.ConnectorFirewallPolicy
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.DirectConnectorDetailScreen
import ai.okou.android.jsonResponse
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val nav = ScreenshotNavigation(instrumentation)
    private val id = "10000000-1000-4000-8000-000000000003"

    private fun text(s: String) = By.pkg(app.packageName).text(s)

    private val scroll
        get() = By.pkg(app.packageName).scrollable(true)

    private fun capture(file: String) {
        device.waitForIdle()
        ScreenshotCapture.capture(file)
    }

    private fun failWithDiagnostics(error: Throwable): Nothing {
        runCatching { takeScreenshot().writeToTestStorage("failure.png") }
            .onFailure(error::addSuppressed)
        runCatching {
                TestStorage().openOutputFile("hierarchy.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            }
            .onFailure(error::addSuppressed)
        throw error
    }

    private fun panel(dark: Boolean) {
        ChatListApiFixture().use { api ->
            val writes = AtomicInteger()
            api.commandResponse = { request ->
                when {
                    request.requestUrl?.encodedPath != "/api/artifacts/$id/visibility" -> null
                    request.method == "PATCH" -> {
                        writes.incrementAndGet()
                        MockResponse().setResponseCode(503)
                    }
                    else ->
                        jsonResponse(
                            """{"artifactId":"$id","kind":"file","visibility":"public","audienceRole":"viewer","ownerUrl":"https://app.okou.ai/artifacts/ownerlink1","shareUrl":"https://app.okou.ai/artifacts/sharedlnk1","shortUrl":"https://app.okou.ai/artifacts/sharedlnk1","organization":{"id":"org","name":"Launch team"}}""",
                        )
                }
            }
            val source = ArtifactLinkSource.File(id)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    scenario.onActivity { activity ->
                        val model =
                            ViewModelProvider(
                                activity,
                                viewModelFactory {
                                    initializer {
                                        ArtifactCatalogModel(
                                            api.service.artifacts,
                                            sessionFailure = {},
                                        )
                                    }
                                },
                            )[ArtifactCatalogModel::class.java]
                        activity.setContent {
                            OkouTheme(dark = dark) {
                                Surface(Modifier.fillMaxSize()) {
                                    ArtifactLinkControls(
                                        id,
                                        source,
                                        "Release checklist",
                                        model,
                                        {},
                                    ) { actions ->
                                        val link = checkNotNull(actions)
                                        LaunchedEffect(Unit) { link.refresh() }
                                        LaunchedEffect(link.state.usable) {
                                            if (link.state.usable != null) {
                                                link.manage()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    nav.await(text("Manage access"))
                    device.waitForIdle()
                    fun showAccess(label: String) {
                        val target = text("$label · Anyone with the link · Link role · Viewer")
                        repeat(6) {
                            if (device.hasObject(target)) return
                            nav.await(scroll).scroll(Direction.UP, 1f)
                        }
                        nav.await(target)
                    }
                    showAccess("Current access")
                    fun saveChoice(name: String) {
                        val choice = nav.reveal(scroll, text(name))
                        val row =
                            generateSequence(choice) { it.parent }
                                .first { it.isClickable && it.isEnabled }
                        check(
                            row.visibleBounds.height() >= 48 * app.resources.displayMetrics.density,
                        )
                        row.click()
                        val button =
                            nav.await(text("Save")) { node ->
                                generateSequence(node) { it.parent }
                                    .any { it.isClickable && it.isEnabled }
                            }
                        val save =
                            generateSequence(button) { it.parent }
                                .first { it.isClickable && it.isEnabled }
                        check(
                            save.visibleBounds.height() >=
                                48 * app.resources.displayMetrics.density,
                        )
                        save.click()
                    }
                    saveChoice("Invited people")
                    nav.await(text("Couldn’t confirm access."))
                    showAccess("Last confirmed access")
                    capture(if (dark) "large.png" else "unconfirmed.png")
                    if (!dark) {
                        saveChoice("Anyone with the link")
                        nav.await(
                            text("Current access · Anyone with the link · Link role · Viewer"),
                        )
                        check(writes.get() == 1)
                    }
                } catch (e: Throwable) {
                    failWithDiagnostics(e)
                }
            }
        }
    }

    private fun firewall() {
        val rule = "calendar:write"
        ConnectorApiFixture().use { fixture ->
            fixture.firewallCatalogNamesForSlug = { listOf(rule) }
            fixture.setFirewallGrant(CONNECTOR_CALENDAR, rule, "deny")
            fixture.loseFirewallReply = true
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: ConnectorModel
                try {
                    scenario.onActivity { activity ->
                        model =
                            ViewModelProvider(
                                activity,
                                viewModelFactory {
                                    initializer {
                                        ConnectorModel(fixture.service, { true }) {
                                            throw AssertionError(it)
                                        }
                                    }
                                },
                            )[ConnectorModel::class.java]
                        activity.setContent {
                            OkouTheme(dark = false) {
                                Surface(Modifier.fillMaxSize()) {
                                    DirectConnectorDetailScreen(
                                        model,
                                        CONNECTOR_CALENDAR,
                                        initialPermissions = true,
                                    ) {}
                                }
                            }
                        }
                    }
                    fun applyButton() =
                        nav.await(text("Apply")) { node ->
                                generateSequence(node) { it.parent }
                                    .any {
                                        it.isClickable &&
                                            it.isEnabled &&
                                            it.visibleBounds.height() >=
                                                48 * app.resources.displayMetrics.density
                                    }
                            }
                            .let { node ->
                                generateSequence(node) { it.parent }
                                    .first { it.isClickable && it.isEnabled }
                            }
                    nav.await(text(rule))
                    scenario.onActivity {
                        model.editPermissions(listOf(rule), ConnectorFirewallChoice.AllowAlways)
                    }
                    nav.await(text("Allow always"))
                    applyButton().click()
                    nav.await(text("Couldn’t confirm permissions. Your changes are kept."))
                    check(fixture.firewallWrites.size == 1)
                    capture("allow.png")
                    fixture.loseFirewallReply = false
                    scenario.onActivity {
                        model.editPermissions(listOf(rule), ConnectorFirewallChoice.Deny)
                    }
                    nav.await(text(rule)) {
                        model.uiState.value.permissionDraft.edits[rule] ==
                            ConnectorFirewallChoice.Deny
                    }
                    applyButton()
                    capture("deny.png")
                    applyButton().click()
                    nav.await(text("Apply")) { node ->
                        val state = model.uiState.value
                        fixture.firewallWrites.size == 2 &&
                            state.permissionSave == ConnectorPermissionSave.Idle &&
                            state.confirmedPermissionGrants?.get(rule)?.policy ==
                                ConnectorFirewallPolicy.Deny &&
                            generateSequence(node) { it.parent }
                                .none { it.isClickable && it.isEnabled }
                    }
                } catch (e: Throwable) {
                    failWithDiagnostics(e)
                }
            }
        }
    }

    @Test
    fun unconfirmedAccess() {
        val size =
            Regex("Override size: (\\d+x\\d+)")
                .find(device.executeShellCommand("wm size"))
                ?.groupValues
                ?.get(1)
        val density =
            Regex("Override density: (\\d+)")
                .find(device.executeShellCommand("wm density"))
                ?.groupValues
                ?.get(1)
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val saved = app.snapshotApiPreferences()
        val failures = mutableListOf<Throwable>()
        fun restore(action: () -> Unit) {
            runCatching(action).onFailure { failures.add(it) }
        }
        fun narrow(scale: Float) {
            device.executeShellCommand("wm size 800x2000")
            device.executeShellCommand("wm density 400")
            device.executeShellCommand("settings put system font_scale $scale")
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(value: UiDevice) =
                            app.resources.configuration.let {
                                it.fontScale == scale && it.screenWidthDp == 320
                            }
                    },
                    10000,
                ) == true,
            )
        }
        try {
            firewall()
            panel(dark = false)
            narrow(2f)
            panel(dark = true)
        } catch (e: Throwable) {
            failures.add(e)
        } finally {
            restore {
                device.executeShellCommand(
                    if (font.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $font",
                )
            }
            restore { device.executeShellCommand("wm size ${size ?: "reset"}") }
            restore { device.executeShellCommand("wm density ${density ?: "reset"}") }
            restore { app.restoreApiPreferences(saved) }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
