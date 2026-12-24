package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.preferences.MemberLocale
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.res.Configuration
import android.os.LocaleList
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun templates() {
        capture("normal", 360, 1f, false, "en-US")
        capture("large", 320, 1.5f, true, "zh-Hans")
        capture("largest", 320, 2f, false, "en-US")
    }

    private fun capture(name: String, width: Int, scale: Float, dark: Boolean, locale: String) =
        runNativeCase("failure-$name.png", "failure-$name.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val memberLocale = if (locale == "zh-Hans") MemberLocale.ZH_HANS else MemberLocale.EN_US
            replace(app::initialPreferences, testPreferences().copy(locale = memberLocale))
            val fixture = autoClose(ComposerApiFixture())
            ComposerTemplateFixture.install(fixture)
            val workspace = LatchGate()
            val workspaceRows =
                (1..12).joinToString(prefix = "[", postfix = "]") { index ->
                    ComposerTemplateFixture.Workspace.removeSurrounding("[", "]")
                        .replace("周报", if (index == 1) "周报" else "Report $index")
                        .replace(
                            ComposerTemplateFixture.CustomId,
                            "94275ba7-29a4-41c4-8248-${100000000000L + index}",
                        )
                }
            if (name == "normal") {
                onCleanup { workspace.release.countDown() }
                fixture.chats.interceptCommandPath("/api/user-templates", "GET") {
                    workspace.hold()
                    jsonResponse(workspaceRows)
                }
            }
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
            val draft = if (scale == 2f) "" else if (dark) "周报" else "Use this"
            val custom =
                """{"type":"template","titleSnapshot":"周报","template":{
                "type":"custom","selection":{"userTemplateId":"${ComposerTemplateFixture.CustomId}"}}}"""
            fixture.drafts["/api/chat-drafts/composer"] =
                if (dark)
                    Json.parseToJsonElement(
                            """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"用"},$custom]},
                       "draftAttachments":null}""",
                        )
                        .jsonObject
                else plainDraftDocument(draft)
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
                        // The editor uses word joiners to keep short CJK reference names together.
                        nav.await(editText(true)) {
                            it.text?.replace("\u2060", "")?.contains(draft.trim()) == true
                        }
                    }
                    val templates = app.getString(R.string.composer_templates)
                    editor(enabled = true).click()
                    awaitIme(scenario, true)
                    if (name == "normal") {
                        check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                        repeat(4) {
                            check(
                                device.pressKeyCode(
                                    KeyEvent.KEYCODE_DPAD_LEFT,
                                    KeyEvent.META_SHIFT_ON,
                                ),
                            )
                        }
                        snap("before")
                    }
                    if (draft.isEmpty()) {
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        awaitIme(scenario, false)
                        nav.await(editText(true).focused(false))
                        desc(R.string.chat_options_open).click()
                        row(templates).click()
                        nav.await(app.pkgText("Weekly Review"))
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        row(templates)
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        nav.await(editText(true).focused(false))
                        awaitIme(scenario, false)
                        snap("cancel")
                        check(fixture.inputs.isEmpty())
                        editor(enabled = true).click()
                        awaitIme(scenario, true)
                    }
                    desc(R.string.chat_options_open).click()
                    row(templates)
                    snap("options")
                    row(templates).click()
                    if (name == "normal") {
                        try {
                            nav.await(app.pkgText("Weekly Review"))
                            check(device.waitCondition { workspace.started.count == 0L })
                            snap("pending")
                        } finally {
                            workspace.release.countDown()
                        }
                    }
                    nav.await(app.pkgText("周报"))
                    if (name != "normal") nav.await(app.pkgText("Weekly Review"))
                    snap("picker")
                    if (name == "normal") {
                        row("Weekly Review")
                        snap("scrolled")
                        val label = app.pkgText("Weekly Review")
                        val before = nav.await(label).visibleBounds
                        row("Weekly Review").click()
                        nav.await(app.pkgText("PPTX"))
                        val reload = LatchGate()
                        fixture.chats.interceptCommandPath("/api/user-templates", "GET") {
                            reload.hold()
                            jsonResponse(workspaceRows)
                        }
                        try {
                            scenario.recreate()
                            nav.await(app.pkgText("PPTX"))
                            check(device.waitCondition { reload.started.count == 0L })
                            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                            nav.await(app.pkgText("Watercolor"))
                        } finally {
                            reload.release.countDown()
                        }
                        nav.await(app.pkgText("Report 12"))
                        nav.await(label) { it.visibleBounds == before }
                        snap("return")
                        check(fixture.inputs.isEmpty())
                    }
                    row("Weekly Review").click()
                    nav.await(app.pkgText("PPTX"))
                    row("PPTX").click()
                    row("Warm Sand").click()
                    val insert = app.pkgText(R.string.composer_template_insert).enabled(true)
                    nav.await(insert)
                    if (name == "normal") {
                        scenario.recreate()
                        nav.await(insert)
                    }
                    snap("settings")
                    if (!dark) {
                        fun syncDraft(body: String) {
                            fixture.drafts["/api/chat-drafts/composer"] = plainDraftDocument(body)
                            (app.realtimeService as TestRealtimeService).invalidate(
                                ChatChanges(draftTargets = setOf("new")),
                            )
                            check(
                                device.waitCondition {
                                    var observed: String? = null
                                    scenario.onActivity {
                                        observed =
                                            ViewModelProvider(it)[SessionModel::class.java]
                                                .uiState
                                                .value
                                                .ready
                                                ?.composer
                                                ?.uiState
                                                ?.value
                                                ?.entry(ComposerTarget())
                                                ?.text
                                    }
                                    observed == body
                                },
                            )
                        }
                        syncDraft("Updated elsewhere")
                        nav.await(insert).click()
                        nav.await(app.pkgText(R.string.composer_template_insert_failed))
                        nav.await(insert)
                        check(fixture.inputs.isEmpty())
                        snap("rejected")
                        syncDraft(draft)
                        check(
                            device.waitGone(app.pkgText(R.string.composer_template_insert_failed)),
                        )
                    }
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
                    check(expected in parts) { "$parts" }
                    if (name == "normal") {
                        check(
                            parts.first() ==
                                Json.parseToJsonElement("""{"type":"text","text":"Use "}"""),
                        ) {
                            "$parts"
                        }
                    }
                    if (dark) check(Json.parseToJsonElement(custom) in parts) { "$parts" }
                    val count = if (draft.isEmpty()) 1 else if (dark) 3 else 2
                    check(parts.size == count) { "$parts" }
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
