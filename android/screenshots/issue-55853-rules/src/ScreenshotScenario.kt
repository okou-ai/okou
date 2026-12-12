package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val nav = ScreenshotNavigation(instrumentation)
    private val list = By.pkg(app.packageName).scrollable(true)

    private fun label(value: String) = By.pkg(app.packageName).textContains(value)

    private fun click(target: UiObject2) {
        var control = target
        while (!control.isClickable) control = checkNotNull(control.parent)
        check(control.isEnabled && control.visibleBounds.height() >= 48)
        control.click()
    }

    private fun event(id: String, type: String, config: String, enabled: Boolean = true) =
        """{"id":"$id","ownerUserId":"user-a","enabled":$enabled,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"$type","eventConfig":$config,"schedule":null,"scheduleSummary":null}"""

    private fun webhook(id: String) =
        """{"id":"$id","ownerUserId":"user-a","enabled":true,"chatThreadId":"$CHAT_PERSONAL","nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"webhook-received","eventConfig":{"provider":"webhook","event":"received","auth":{"mode":"hmac-sha256"}},"schedule":null,"scheduleSummary":null,"secretLastFour":"abcd","lastReceivedAt":null}"""

    private val firstHook = "1623c299-f614-4177-9044-6f9deab58714"
    private val secondHook = "1623c299-f614-4177-9044-6f9deab58715"
    private val first = "9a737fd8-a129-45a9-b361-9b42b8bc8345"
    private val second = "9a737fd8-a129-45a9-b361-9b42b8bc8367"
    private val connector = "9b44cb03-7452-416b-8470-9306de4313c7"
    private val firstDatabase = "8bd4cf61-93ab-4b49-82f7-675f46fe3db1"
    private val secondDatabase = "8bd4cf61-93ab-4b49-82f7-675f46fe3db2"
    private val rules =
        listOf(
            event(
                "chat",
                "chat-run-finished",
                """{"provider":"chat","event":"run_finished","chatThreadId":"$first","runStatuses":["failed","cancelled"],"outputPattern":"*release blocked*"}""",
            ),
            event(
                "all",
                "chat-run-finished",
                """{"provider":"chat","event":"run_finished","chatThreadId":"$second"}""",
                false,
            ),
            event(
                "form",
                "google-forms-response-submitted",
                """{"provider":"google-forms","event":"response_submitted","connectorId":"$connector","form":{"id":"survey","title":"Launch feedback","url":"https://example.test/form"}}""",
            ),
            event(
                "page",
                "notion-page-content-updated",
                """{"provider":"notion","event":"page_content_updated","connectorId":"$connector","scope":{"type":"page","page":{"id":"ab82588a-7701-49d0-a61e-16d659cb4068","title":null,"url":"https://example.test/page"}}}""",
            ),
            event(
                "database",
                "notion-page-content-updated",
                """{"provider":"notion","event":"page_content_updated","connectorId":"$connector","scope":{"type":"data_source","dataSource":{"id":"$firstDatabase","title":"Release notes","url":"https://example.test/items"}}}""",
            ),
            event(
                "other-database",
                "notion-page-content-updated",
                """{"provider":"notion","event":"page_content_updated","connectorId":"$connector","scope":{"type":"data_source","dataSource":{"id":"$secondDatabase","title":"Release notes ","url":"https://example.test/other-items"}}}""",
            ),
            webhook(firstHook),
            webhook(secondHook),
        )

    @Test
    fun capture() {
        val size =
            device
                .executeShellCommand("wm size")
                .substringAfter("Override size: ", "")
                .trim()
                .ifEmpty { "reset" }
        val density =
            device
                .executeShellCommand("wm density")
                .substringAfter("Override density: ", "")
                .trim()
                .ifEmpty { "reset" }
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val chat = app.chatService
        val composer = app.composerService
        val search = app.searchService
        val workflows = app.workflows
        val connections = app.connectorService
        val prefs = app.snapshotApiPreferences()
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size 412x920")
            device.executeShellCommand("settings put system font_scale 1.0")
            WorkflowApiFixture().use { fixture ->
                ConnectorApiFixture().use { connectors ->
                    fixture.additionalRules = rules
                    app.chatService = fixture.service
                    app.composerService = fixture.service
                    app.workflows = fixture.service
                    app.searchService = fixture.service
                    app.connectorService = connectors.service
                    ActivityScenario.launch(MainActivity::class.java).use { activity ->
                        try {
                            fun configured(width: Int, scale: Float) {
                                check(
                                    device.wait(
                                        Condition<UiDevice, Boolean> {
                                            var ready = false
                                            activity.onActivity {
                                                val c = it.resources.configuration
                                                ready =
                                                    c.screenWidthDp == width && c.fontScale == scale
                                            }
                                            ready
                                        },
                                        10000,
                                    ),
                                )
                            }
                            configured(412, 1f)
                            click(
                                nav.await(
                                    By.pkg(app.packageName).desc("Search workspace").enabled(true),
                                ),
                            )
                            click(nav.await(label("Yours & shared")))
                            click(nav.await(label(fixture.releaseTitle)))
                            click(nav.await(label("Automations")))
                            nav.await(label("Watched chat · $first"))
                            nav.reveal(list, label("Run outcome · Completed, Failed, Canceled"))
                            device.waitForIdle()
                            ScreenshotCapture.capture("chat.png")
                            nav.reveal(list, label("Data source · Release notes"))
                            device.waitForIdle()
                            ScreenshotCapture.capture("sources.png")
                            nav.reveal(list, label("Rule ID · $firstHook"))
                            nav.await(label(firstDatabase))
                            nav.await(label(secondDatabase))
                            device.waitForIdle()
                            ScreenshotCapture.capture("titles.png")
                            nav.reveal(list, label(fixture.ruleTitle))
                            nav.await(label("Rule ID · $firstHook"))
                            nav.await(label("Rule ID · $secondHook"))
                            device.waitForIdle()
                            ScreenshotCapture.capture("webhooks.png")
                            repeat(5) {
                                if (!device.hasObject(label("Add automation")))
                                    nav.await(list)
                                        .scroll(androidx.test.uiautomator.Direction.UP, 0.7f)
                            }
                            nav.await(label("Add automation"))
                            device.executeShellCommand("wm size 320x900")
                            configured(320, 1f)
                            device.executeShellCommand("settings put system font_scale 2.0")
                            configured(320, 2f)
                            // At 200% the tabs are also scrollable. Target the vertical rules list.
                            val chatList =
                                By.pkg(app.packageName)
                                    .scrollable(true)
                                    .hasDescendant(By.textContains("Watched chat"))
                            nav.reveal(
                                chatList,
                                By.pkg(app.packageName)
                                    .clickable(true)
                                    .hasDescendant(By.text("Pause")),
                                requireFullAction = true,
                            )
                            nav.await(label("Output pattern · *release blocked*"))
                            device.waitForIdle()
                            ScreenshotCapture.capture("large.png")
                            nav.reveal(
                                chatList,
                                By.pkg(app.packageName)
                                    .clickable(true)
                                    .hasDescendant(By.text("Enable")),
                                requireFullAction = true,
                            )
                            nav.await(label("Run outcome · Completed, Failed, Canceled"))
                            device.waitForIdle()
                            ScreenshotCapture.capture("enable.png")
                            val rulesList =
                                By.pkg(app.packageName)
                                    .scrollable(true)
                                    .hasDescendant(By.textContains(" · "))
                            val source = nav.reveal(rulesList, label(firstDatabase))
                            if (source.visibleBounds.top > 380) {
                                nav.await(rulesList)
                                    .scroll(androidx.test.uiautomator.Direction.DOWN, 0.4f)
                            }
                            nav.await(label(firstDatabase))
                            device.waitForIdle()
                            ScreenshotCapture.capture("narrow-title.png")
                        } catch (failure: Throwable) {
                            runCatching { ScreenshotCapture.capture("failure.png") }
                                .onFailure(failure::addSuppressed)
                            runCatching {
                                    TestStorage().openOutputFile("failure.xml").use {
                                        device.dumpWindowHierarchy(it)
                                    }
                                }
                                .onFailure(failure::addSuppressed)
                            throw failure
                        }
                    }
                }
            }
        } finally {
            app.chatService = chat
            app.composerService = composer
            app.searchService = search
            app.workflows = workflows
            app.connectorService = connections
            app.restoreApiPreferences(prefs)
            device.executeShellCommand(
                if (font.toFloatOrNull() == null) "settings delete system font_scale"
                else "settings put system font_scale $font",
            )
            device.executeShellCommand("wm size $size")
            device.executeShellCommand("wm density $density")
        }
    }
}
