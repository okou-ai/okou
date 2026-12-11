package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val nav = ScreenshotNavigation(instrumentation)
    private val scrollable = By.pkg(app.packageName).scrollable(true)

    @Test
    fun lightPermissions() =
        withPermissions("light") { _, _ ->
            expandGroups()
            ScreenshotCapture.capture("light-groups.png")

            click(batchMenu())
            val batchChoice = label(R.string.connector_access_allow_always)
            nav.await(batchChoice)
            check(!device.hasObject(label(R.string.connector_permissions_reset)))
            ScreenshotCapture.capture("light-category-menu.png")
            check(device.pressBack())
            check(device.wait(Until.gone(batchChoice), 10_000))

            click(description(R.string.chat_more_actions))
            nav.await(label(R.string.connector_permissions_reset))
            ScreenshotCapture.capture("light-reset-menu.png")
        }

    @Test
    fun darkPermissions() =
        withPermissions("dark", dark = true) { _, fixture ->
            expandGroups()
            ScreenshotCapture.capture("dark-groups.png")
            stageBatchEdit()
            captureSaveFailure(fixture, "dark-save-failure.png")
        }

    @Test
    fun shortWindowWithLargeText() =
        withPermissions("short-large", dark = true) { scenario, fixture ->
            setViewport(320, 450, 2f)
            nav.await(description(R.string.connector_permissions_search))
            val scope = label(R.string.connector_permissions_scope)
            nav.await(scope)
            lateinit var model: ConnectorModel
            scenario.onActivity {
                model =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.connectors,
                    )
            }
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(value: UiDevice): Boolean =
                            model.uiState.value.let { state ->
                                state.permissionsOpen &&
                                    state.permissions.data != null &&
                                    state.permissions.startedAt == null &&
                                    state.permissionGrants.data != null
                            }
                    },
                    10_000,
                ),
            )
            fixture.failPermissionReads = true
            scenario.onActivity { model.resume() }
            val feedback = nav.await(label(R.string.connector_refresh_failed))
            val viewport = nav.await(scrollable).visibleBounds
            check(feedback.visibleBounds.centerY() > viewport.centerY())
            nav.await(scope)
            ScreenshotCapture.capture("short-large-refresh-failure.png")
            check(device.wait(Until.gone(label(R.string.connector_refresh_failed)), 10_000))
            fixture.failPermissionReads = false
            nav.reveal(scrollable, batchMenu())
            stageBatchEdit()
            captureSaveFailure(fixture, "short-large-save-failure.png", inline = true)
        }

    private fun withPermissions(
        name: String,
        dark: Boolean = false,
        test: (ActivityScenario<MainActivity>, ConnectorApiFixture) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChats = app.chatService
        val previousConnectors = app.connectorService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val previousSize =
            device.executeShellCommand("wm size").substringAfter("Override size: ", "reset").trim()
        val previousFont = device.executeShellCommand("settings get system font_scale").trim()
        val previousNight =
            device
                .executeShellCommand("cmd uimode night")
                .substringAfter(":")
                .trim()
                .substringBefore(' ')

        ChatListApiFixture().use { chats ->
            ConnectorApiFixture().use { fixture ->
                fixture.firewallCatalogNamesForSlug = {
                    listOf("calendars:read", "calendars:write", "events:read")
                }
                fixture.firewallPermissionCategories =
                    Json.parseToJsonElement(
                            """{"categories":{"calendars:read":"Calendar","calendars:write":"Calendar","events:read":"Events"},"displayOrder":["Calendar","Events"]}""",
                        )
                        .jsonObject
                try {
                    device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
                    setViewport(412, 820, 1f)
                    app.chatService = chats.service
                    app.connectorService = fixture.service
                    val id = UUID.randomUUID().toString()
                    auth.state.value =
                        testAuthenticationState(
                            user = "permissions-$id",
                            session = "permissions-$id",
                        )
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        try {
                            device.awaitChatList(app)
                            // The inactive search field opens on touch focus.
                            nav.await(description(R.string.chat_search_workspace)).click()
                            click(label(R.string.connector_title))
                            click(text("Google Calendar"))
                            val permissions = label(R.string.connector_permissions)
                            nav.reveal(scrollable, permissions)
                            click(permissions)
                            nav.await(description(R.string.connector_permissions_search))
                            nav.await(label(R.string.connector_permissions_scope))
                            nav.await(batchMenu()) { it.isEnabled }
                            scenario.onActivity {
                                val night =
                                    it.resources.configuration.uiMode and
                                        Configuration.UI_MODE_NIGHT_MASK
                                check(
                                    night ==
                                        if (dark) Configuration.UI_MODE_NIGHT_YES
                                        else Configuration.UI_MODE_NIGHT_NO,
                                )
                            }
                            test(scenario, fixture)
                        } catch (failure: Throwable) {
                            runCatching { ScreenshotCapture.capture("$name-diagnostic.png") }
                                .onFailure(failure::addSuppressed)
                            runCatching {
                                    TestStorage()
                                        .openOutputFile("$name-diagnostic.xml")
                                        .use(device::dumpWindowHierarchy)
                                }
                                .onFailure(failure::addSuppressed)
                            throw failure
                        }
                    }
                } finally {
                    auth.state.value = previousAuth
                    app.chatService = previousChats
                    app.connectorService = previousConnectors
                    app.restoreApiPreferences(preferences)
                    cache.restore()
                    device.executeShellCommand("wm size $previousSize")
                    device.executeShellCommand(
                        if (previousFont.toFloatOrNull() == null)
                            "settings delete system font_scale"
                        else "settings put system font_scale $previousFont",
                    )
                    if (previousNight in setOf("yes", "no", "auto", "custom")) {
                        device.executeShellCommand("cmd uimode night $previousNight")
                    }
                }
            }
        }
    }

    private fun setViewport(width: Int, height: Int, fontScale: Float) {
        val density = app.resources.displayMetrics.density
        val widthPx = (width * density).roundToInt()
        val heightPx = (height * density).roundToInt()
        device.executeShellCommand("wm size ${widthPx}x$heightPx")
        device.executeShellCommand("settings put system font_scale $fontScale")
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(value: UiDevice): Boolean =
                        app.resources.configuration.let {
                            it.screenWidthDp == width &&
                                it.fontScale == fontScale &&
                                value.displayHeight == heightPx
                        }
                },
                10_000,
            ),
        ) {
            "Display should be ${width}dp × ${height}dp at $fontScale font scale"
        }
    }

    private fun expandGroups() {
        click(text("Calendar"))
        click(text("Events"))
        nav.await(text("calendars:write"))
        nav.await(text("events:read"))
    }

    private fun stageBatchEdit() {
        click(batchMenu())
        click(label(R.string.connector_access_allow_always))
    }

    private fun captureSaveFailure(
        fixture: ConnectorApiFixture,
        name: String,
        inline: Boolean = false,
    ) {
        fixture.firewallWriteStatus = 500
        val apply = label(R.string.connector_permissions_apply)
        if (inline) nav.scrollToEnd(scrollable)
        click(apply)
        val error = label(R.string.connector_permissions_save_failed)
        if (inline) {
            nav.reveal(scrollable, error)
            nav.scrollToEnd(scrollable)
        }
        val status = nav.await(error)
        val action = nav.await(apply) { it.isEnabled }
        check(status.visibleBounds.bottom <= action.visibleBounds.top)
        check(fixture.firewallWrites.size == 1)
        ScreenshotCapture.capture(name)
    }

    private fun text(value: String) = By.pkg(app.packageName).text(value)

    private fun label(id: Int) = text(app.getString(id))

    private fun description(id: Int) = By.pkg(app.packageName).desc(app.getString(id))

    private fun batchMenu() =
        By.pkg(app.packageName)
            .desc(app.getString(R.string.connector_permissions_group_actions, "Calendar"))

    private fun click(selector: BySelector) {
        fun action(node: UiObject2) =
            generateSequence(node) { it.parent }
                .firstOrNull {
                    it.isEnabled && it.isClickable && !it.visibleBounds.isEmpty
                }
        val labeled = nav.await(selector) { action(it) != null }
        checkNotNull(action(labeled)).click()
    }
}
