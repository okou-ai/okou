package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.preferences.MemberLocale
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
    fun profiles() {
        capture("regular", 360, 1f, false)
        capture("large", 320, 1.5f, true)
    }

    private fun capture(name: String, width: Int, scale: Float, dark: Boolean) =
        runNativeCase("failure-$name.png", "failure-$name.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ComposerApiFixture())
            val chrome = ChromeMentionFixture(fixture)
            replace(app::chatService, chrome)
            replace(app::composerService, fixture.service)
            replace(app::remoteDeviceDirectoryService, fixture.service.remoteDeviceDirectory)
            replace(app::journalStore, createJournal("mention-$name-"))
            auth.state.value = testAuthenticationState()
            val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
            val previous = mode.nightMode
            val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
            val languages = locales.applicationLocales
            val automation = instrumentation.uiAutomation
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { mode.nightMode = previous }
            onCleanup { locales.applicationLocales = languages }
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            val chinese = dark
            val locale = if (chinese) MemberLocale.ZH_HANS else MemberLocale.EN_US
            replace(app::initialPreferences, testPreferences().copy(locale = locale))
            locales.applicationLocales =
                LocaleList.forLanguageTags(if (chinese) "zh-Hans" else "en-US")
            val label = if (chinese) "个人" else "Personal"
            val work = if (chinese) "工作" else "Work"
            val saved = chrome.work.copy(name = label)
            val added = chrome.second.copy(name = work)
            chrome.discover = {
                listOf(saved, added, added.copy(profileId = "33669900-0000-4000-8000-000000000003"))
            }
            val prose = if (chinese) "请用 " else "Use "
            val end = if (chinese) " 查看周报" else " to check the weekly report"
            fixture.drafts["/api/chat-drafts/composer"] =
                Json.parseToJsonElement(
                        """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"$prose"},
                {"type":"text","text":"@MacBook","remoteDeviceId":"$MentionDeviceId","chromeProfiles":[${Json.encodeToJsonElement(saved)}]},
                {"type":"text","text":"$end"}]},"draftAttachments":null}""",
                    )
                    .jsonObject
            withDisplayOverrides(
                size = "${width*2}x1920",
                density = 320,
                fontScale = scale.toString(),
            ) {
                withTrackedMain { scenario ->
                    check(
                        device.waitCondition {
                            val config = app.resources.configuration
                            config.fontScale == scale &&
                                config.screenWidthDp == width &&
                                (config.locales[0].language == "zh") == chinese &&
                                (config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                                    Configuration.UI_MODE_NIGHT_YES) == dark
                        },
                    ) {
                        "Display $name: ${app.resources.configuration}"
                    }
                    fun snap(tag: String) {
                        instrumentation.waitForIdleSync()
                        device.waitForIdle()
                        ScreenCapture.takeScreenshot("$name-$tag.png")
                    }
                    fun readEditor(requireFocus: Boolean = false): String? =
                        device
                            .findObject(editText(true).apply { if (requireFocus) focused(true) })
                            ?.text
                            ?.replace("\u2060", "")

                    val nav = CaptureNavigation(instrumentation)
                    fun action(title: String) =
                        nav.reveal(
                            app.pkgSelector().scrollable(true),
                            app.pkgSelector().text(title),
                        )
                    try {
                        text(R.string.chat_new_message).click()
                        check(device.waitCondition { readEditor()?.contains(label) == true }) {
                            "Restored ${readEditor()}"
                        }
                        check(chrome.hosts.isEmpty())
                        desc(R.string.chat_options_open).click()
                        action(app.getString(R.string.composer_chrome_profiles)).click()
                        action("445566").click()
                        nav.await(
                            app.pkgSelector()
                                .checked(true)
                                .hasDescendant(app.pkgSelector().text("445566")),
                        )
                        snap("picker")
                        nav.await(
                                app.pkgSelector()
                                    .text(app.getString(R.string.composer_chrome_apply)),
                            )
                            .click()
                        check(device.waitCondition { readEditor()?.contains(work) == true }) {
                            "Updated ${readEditor()}"
                        }
                        check(fixture.inputs.isEmpty())
                        snap("editor")
                        nav.await(
                                app.pkgDesc(UiR.string.composer_send).clickable(true).enabled(true),
                            )
                            .click()
                        check(device.waitCondition { fixture.inputs.isNotEmpty() })
                        val parts =
                            fixture.inputs.values
                                .single()
                                .getValue("userMessage")
                                .jsonObject
                                .getValue("parts")
                                .jsonArray
                        check(
                            parts
                                .single { it.jsonObject.stringField("type") == "remote_device" }
                                .jsonObject["chromeProfiles"] ==
                                Json.encodeToJsonElement(listOf(saved, added)),
                        )
                        if (scenario.isImeVisible()) {
                            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                            awaitIme(scenario, false)
                        }
                        nav.await(app.pkgSelector().textContains(work)) {
                            it.className.toString() != "android.widget.EditText"
                        }
                        check(chrome.hosts == listOf(MentionDeviceId))
                        snap("sent")
                    } catch (failure: Throwable) {
                        val nodes =
                            device.findObjects(app.pkgSelector()).mapNotNull {
                                it.contentDescription ?: it.text
                            }
                        android.util.Log.e("ChromeCapture", "$name visible controls $nodes")
                        throw failure
                    }
                }
            }
        }
}
