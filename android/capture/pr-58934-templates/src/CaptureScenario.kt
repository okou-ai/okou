package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.core.ui.R as UiR
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.res.Configuration
import android.os.LocaleList
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun templates() {
        capture("normal", 360, 1f, false, "en-US")
        capture("large", 320, 1.5f, true, "zh-Hans-CN")
        capture("largest", 320, 2f, false, "en-US")
    }

    private fun capture(name: String, width: Int, scale: Float, dark: Boolean, locale: String) =
        runNativeCase("failure-$name.png", "failure-$name.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ComposerApiFixture())
            ComposerTemplateFixture.install(fixture)
            DefaultModelApiFixture(fixture.chats)
            replace(app::chatService, fixture.service)
            replace(app::recoveryService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::workflows, fixture.service.workflowService)
            replace(app::journalStore, createJournal("templates-$name-"))
            auth.state.value = testAuthenticationState()
            val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
            val original = locales.applicationLocales
            onCleanup { locales.applicationLocales = original }
            locales.applicationLocales = LocaleList.forLanguageTags(locale)
            val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
            val previous = mode.nightMode
            val automation = instrumentation.uiAutomation
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { mode.nightMode = previous }
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            val draft = if (scale == 2f) "" else if (dark) "整理周报，用" else "Use "
            fixture.drafts["/api/chat-drafts/composer"] = plainDraftDocument(draft)
            withDisplayOverrides(
                size = "${width*2}x1920",
                density = 320,
                fontScale = scale.toString(),
            ) {
                withTrackedMain { scenario ->
                    val nav = CaptureNavigation(instrumentation)
                    check(
                        device.waitCondition {
                            val config = app.resources.configuration
                            config.fontScale == scale &&
                                config.screenWidthDp == width &&
                                config.locales[0].language == locale.substringBefore('-') &&
                                (config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                                    Configuration.UI_MODE_NIGHT_YES) == dark
                        },
                    ) {
                        "Display $name ${app.resources.configuration}"
                    }
                    fun snap(tag: String) {
                        instrumentation.waitForIdleSync()
                        device.waitForIdle()
                        ScreenCapture.takeScreenshot("$name-$tag.png")
                    }
                    fun row(value: String) =
                        nav.reveal(
                            app.pkgSelector().scrollable(true),
                            app.pkgSelector()
                                .clickable(true)
                                .enabled(true)
                                .hasDescendant(app.pkgText(value)),
                            requireFullAction = true,
                        )
                    text(R.string.chat_new_message).click()
                    if (draft.isNotEmpty()) {
                        nav.await(editText(true)) { it.text?.contains(draft.trim()) == true }
                    }
                    editor(enabled = true).click()
                    awaitIme(scenario, true)
                    desc(R.string.chat_options_open).click()
                    val templates = app.getString(R.string.composer_templates)
                    row(templates)
                    snap("options")
                    row(templates).click()
                    nav.await(app.pkgText("周报"))
                    nav.await(app.pkgText("Weekly Review"))
                    snap("picker")
                    row("Weekly Review").click()
                    nav.await(app.pkgText("PPTX"))
                    row("PPTX").click()
                    row("Warm Sand").click()
                    val insert = app.pkgText(R.string.composer_template_insert).enabled(true)
                    nav.await(insert)
                    snap("settings")
                    nav.await(insert).click()
                    nav.await(editText(true)) { it.text?.contains("Review") == true }
                    awaitIme(scenario, true)
                    val send = app.pkgDesc(UiR.string.composer_send).clickable(true).enabled(true)
                    nav.await(send)
                    check(fixture.inputs.isEmpty())
                    snap("edit")
                    check(device.pressKeyCode(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON))
                    snap("selected")
                    nav.await(send).click()
                    check(device.waitCondition { fixture.inputs.isNotEmpty() })
                    val sent = fixture.inputs.values.single()
                    val parts = sent.getValue("userMessage").jsonObject.getValue("parts").jsonArray
                    val expected =
                        Json.parseToJsonElement(
                            """{"type":"template","titleSnapshot":"Weekly Review","template":{
                            "type":"presentation","selection":{"templateId":"deck:review",
                            "previewUrl":"https://example.org/deck","colorSystemId":"color-system:warm-sand",
                            "outputFormat":"pptx"}}}""",
                        )
                    check(
                        parts.single { it.jsonObject["type"] == JsonPrimitive("template") } ==
                            expected,
                    ) {
                        "$parts"
                    }
                    check(parts.size == if (draft.isEmpty()) 1 else 2) { "$parts" }
                    if (scenario.isImeVisible()) {
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        awaitIme(scenario, false)
                    }
                    nav.await(editText(true)) { it.text?.contains("Review") != true }
                    nav.await(app.pkgSelector().textContains("Review"))
                    snap("sent")
                }
            }
        }
}
