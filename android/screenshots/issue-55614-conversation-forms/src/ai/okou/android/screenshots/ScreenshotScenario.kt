package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlColorMode as ColorMode
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlOptionsItem as Option
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val scroll
        get() = By.pkg(app.packageName).scrollable(true)

    @Test fun light() = matrix("light")

    @Test fun dark() = matrix("dark")

    @Test fun narrow() = matrix("narrow")

    @Test fun short() = matrix("short")

    private fun matrix(mode: String) {
        val previousSize =
            Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        val previousDensity =
            Regex("Override density: (\\d+)").find(shell("wm density"))?.groupValues?.get(1)
        val previousFont = shell("settings get system font_scale")
        val night = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val previousNight = night.nightMode
        val narrow = mode == "narrow" || mode == "short"
        val short = mode == "short"
        val dark = mode == "dark"
        val failures = mutableListOf<Throwable>()
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            if (narrow) {
                shell("wm size 960x${if (short) 900 else 2160}")
                shell("wm density 480")
            }
            val scale = if (narrow) 2f else 1f
            val nightMode =
                if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            shell("settings put system font_scale $scale")
            night.nightMode =
                if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean {
                            val config = app.resources.configuration
                            return config.fontScale == scale &&
                                (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == nightMode &&
                                (!narrow || config.densityDpi == 480)
                        }
                    },
                    10_000,
                ) == true,
            ) {
                "Expected display configuration for $mode, got ${app.resources.configuration}"
            }

            recordFailure(failures) {
                BankingApiFixture(simulateHistory = false).use { api ->
                    api.mutationStatus = 422
                    val initial = bankingStatusFixture()
                    val connection = checkNotNull(initial.connection)
                    val account = connection.accounts.single()
                    api.status =
                        initial.copy(
                            connection =
                                connection.copy(
                                    accounts =
                                        listOf(
                                            account,
                                            account.copy(
                                                id = "88888888-8888-4888-8888-888888888888",
                                                name = "Operating savings",
                                                last4 = "5814",
                                            ),
                                            account.copy(
                                                id = "99999999-9999-4999-8999-999999999999",
                                                name = "Business reserve",
                                                last4 = "6942",
                                            ),
                                        ),
                                ),
                        )
                    inConversation(api.composer, bankingBlock.originalUrl, mode, "banking") {
                        tap("Select accounts", reveal = true)
                        tap("Allow access", reveal = true)
                        footer(R.string.banking_write_failed, R.string.banking_allow)
                        shot("banking-$mode.png")
                    }
                }
            }
            recordFailure(failures) {
                BrowserUserActionFixture(simulateHistory = false).use { api ->
                    val initial = if (dark) "#ffffff" else "#000000"
                    val selected = if (dark) "#000000" else "#ffffff"
                    api.response =
                        browserInputResponse(
                            fields =
                                listOf(
                                    browserInputField(
                                        "accent",
                                        FieldKind.COLOR,
                                        InputType.COLOR,
                                        label = "Accent color",
                                    ) {
                                        it.copy(
                                            colorValue = initial,
                                            colorMode = ColorMode.OPAQUE_SRGB,
                                        )
                                    },
                                    browserInputField(
                                        "plan",
                                        FieldKind.SELECT,
                                        InputType.SELECT_ONE,
                                        required = false,
                                        label = "Plan",
                                    ) {
                                        it.copy(
                                            optionSetFingerprint = "a".repeat(64),
                                            options =
                                                listOf(
                                                    Option(0, "Standard plan", false, true, false),
                                                    Option(1, "Archived plan", true, false, false),
                                                    Option(2, "Team plan", false, false, false),
                                                ),
                                        )
                                    },
                                    browserInputField(
                                        "date",
                                        FieldKind.DATE_TIME,
                                        InputType.DATE,
                                        required = false,
                                        label = "Start date",
                                    ),
                                ),
                        )
                    api.apply = {
                        jsonResponse(
                                """{"error":{"code":"BROWSER_USER_ACTION_INVALID_VALUE","message":"Input rejected"}}""",
                            )
                            .setResponseCode(409)
                    }
                    inConversation(api.composer, browserInputLink, mode, "browser") {
                        tap("Enter input", reveal = true)
                        if (mode == "light") {
                            tap("Apply input", reveal = true)
                            navigation.reveal(scroll, text(R.string.browser_input_field_invalid))
                            check(api.requests.none { it.path.orEmpty().endsWith("/apply") })
                            shot("browser-validation.png")
                        }
                        val swatch =
                            By.pkg(app.packageName)
                                .desc(app.getString(R.string.browser_input_color_choice, selected))
                        fullAction(swatch, selected, reveal = true).click()
                        navigation.await(swatch) { clickableParent(it)?.isChecked == true }
                        if (short) {
                            tap("Apply input", reveal = true)
                            footer(
                                R.string.browser_input_invalid,
                                R.string.browser_input_check_website,
                            )
                        }
                        shot("browser-$mode.png")
                    }
                }
            }
            recordFailure(failures) {
                ComposerApiFixture(simulateHistory = false).use { api ->
                    api.rejectSend = true
                    val defaultName = if (short) ""","default":"Ada"""" else ""
                    val payload =
                        """{"v":1,"title":"Review export request","source":"Example reporting tool","message":"Choose how to prepare this month's report.","requestedSchema":{"type":"object","properties":{"name":{"type":"string","title":"Display name"$defaultName},"access":{"type":"string","title":"Sharing","oneOf":[{"const":"private","title":"Keep private"},{"const":"team","title":"Share with the team"}],"default":"private"},"sections":{"type":"array","title":"Sections","items":{"type":"string","enum":["Overview","Trends","Next steps"]}},"csv":{"type":"boolean","title":"Include a CSV copy"}},"required":["name"]}}"""
                    val encoded = payload.encodeUtf8().base64Url().trimEnd('=')
                    val link =
                        "/elicitation/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa?payload=$encoded&threadId=$CHAT_PERSONAL"
                    inConversation(api, link, mode, "elicitation") {
                        tap("Answer", reveal = true)
                        if (short || mode == "light") tap("Submit", reveal = true)
                        if (short)
                            footer(R.string.elicitation_write_failed, R.string.elicitation_submit)
                        else if (mode == "light")
                            navigation.await(text(R.string.elicitation_required))
                        else if (narrow)
                            navigation.reveal(
                                scroll,
                                By.pkg(app.packageName).text("Share with the team"),
                            )
                        else navigation.await(By.pkg(app.packageName).textContains("Display name"))
                        shot("elicitation-$mode.png")
                    }
                }
            }
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            clean(
                failures,
                { night.nightMode = previousNight },
                { shell("wm size ${previousSize ?: "reset"}") },
                { shell("wm density ${previousDensity ?: "reset"}") },
                {
                    if (previousFont == "null") shell("settings delete system font_scale")
                    else shell("settings put system font_scale $previousFont")
                },
                { instrumentation.uiAutomation.dropShellPermissionIdentity() },
            )
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun inConversation(
        api: ComposerApiFixture,
        link: String,
        mode: String,
        form: String,
        body: () -> Unit,
    ) {
        val authentication = app.authentication as TestAuthentication
        val previousAuth = authentication.state.value
        val previousChats = app.chatService
        val previousComposer = app.composerService
        val previousRealtime = app.realtimeService
        val previousInitial = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        var scenario: ActivityScenario<MainActivity>? = null
        val failures = mutableListOf<Throwable>()
        try {
            val previousResponse = api.chats.commandResponse
            api.chats.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/feature-switches/enabled")
                    jsonResponse("""{"enabled":["mcpFormElicitation"]}""")
                else previousResponse(request)
            }
            api.chats.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        "conversation-form-request",
                        23,
                        CHAT_PERSONAL,
                        payload = """{"content":${JsonPrimitive(link)}}""",
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        37,
                        CHAT_PERSONAL,
                        "run.completed",
                        "null",
                    ),
                ),
            )
            app.chatService = api.service
            app.composerService = api.service
            app.realtimeService = TestRealtimeService()
            app.initialPreferences =
                testPreferences()
                    .copy(
                        theme =
                            if (mode == "dark") UserPreferencesTheme.DARK
                            else UserPreferencesTheme.LIGHT,
                    )
            authentication.state.value =
                testAuthenticationState(user = "forms-screenshot-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            scenario.onActivity { activity ->
                val config = activity.resources.configuration
                if (mode == "narrow" || mode == "short") {
                    check(config.densityDpi == 480 && config.fontScale == 2f) { config.toString() }
                    val bounds = activity.windowManager.currentWindowMetrics.bounds
                    check(bounds.width() == 960) { bounds.toString() }
                    if (mode == "short") check(bounds.height() < 480 * 3) { bounds.toString() }
                }
            }
            device.awaitChatList(app)
            tap("Personal chat", reveal = mode == "short")
            body()
        } catch (failure: Throwable) {
            failures += failure
            try {
                ScreenshotCapture.capture("$form-$mode-failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
            try {
                TestStorage().openOutputFile("$form-$mode-hierarchy.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
        } finally {
            clean(
                failures,
                { close(scenario) },
                {
                    app.chatService = previousChats
                    app.composerService = previousComposer
                    app.realtimeService = previousRealtime
                    app.initialPreferences = previousInitial
                },
                {
                    authentication.state.value = previousAuth
                    app.restoreApiPreferences(preferences)
                },
                { cache.restore() },
            )
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun close(scenario: ActivityScenario<MainActivity>?) {
        if (scenario == null) return
        val jobs = mutableSetOf<Job>()
        try {
            scenario.onActivity { activity ->
                val session = ViewModelProvider(activity)[SessionModel::class.java]
                val ready = session.uiState.value.ready
                for (model in
                    listOfNotNull(
                        session,
                        ready?.chats,
                        ready?.composer,
                        ready?.bankingActions,
                        ready?.browserUserActions,
                        ready?.elicitationActions,
                    )) {
                    model.viewModelScope.coroutineContext[Job]?.let(jobs::add)
                }
            }
        } finally {
            scenario.close()
            runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
        }
    }

    private fun tap(label: String, reveal: Boolean = false) {
        fullAction(label, reveal).click()
    }

    private fun fullAction(label: String, reveal: Boolean) =
        fullAction(By.pkg(app.packageName).text(label), label, reveal)

    private fun fullAction(selector: BySelector, label: String, reveal: Boolean): UiObject2 {
        val text = if (reveal) navigation.reveal(scroll, selector) else navigation.await(selector)
        val control = clickableParent(text)
        val minHeight = (48 * app.resources.displayMetrics.density).toInt()
        if (control != null && control.isEnabled && control.visibleBounds.height() >= minHeight) {
            return control
        }
        check(reveal) { "Expected a full touch target for $label" }
        val action =
            if (text.isClickable) By.copy(selector).clickable(true)
            else By.pkg(app.packageName).clickable(true).hasDescendant(By.copy(selector))
        return navigation.reveal(scroll, action, requireFullAction = true)
    }

    private fun clickableParent(node: UiObject2): UiObject2? =
        generateSequence(node) { it.parent }.firstOrNull { it.isClickable }

    private fun text(label: Int) = By.pkg(app.packageName).text(app.getString(label))

    private fun footer(status: Int, action: Int) {
        navigation.reveal(scroll, text(status))
        val button = fullAction(app.getString(action), reveal = true).visibleBounds
        navigation.await(text(R.string.settings_cancel))
        val notice = navigation.await(text(status)).visibleBounds
        check(notice.bottom <= button.top) {
            "Footer status overlaps the action: $notice and $button"
        }
    }

    private fun shot(name: String) {
        instrumentation.waitForIdleSync()
        ScreenshotCapture.capture(name)
    }

    private fun shell(command: String) = device.executeShellCommand(command).trim()

    private fun clean(failures: MutableList<Throwable>, vararg steps: () -> Unit) {
        for (step in steps) recordFailure(failures, step)
    }

    private fun recordFailure(failures: MutableList<Throwable>, step: () -> Unit) {
        try {
            step()
        } catch (failure: Throwable) {
            failures += failure
        }
    }
}
