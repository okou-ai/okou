package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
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
    fun mentions() {
        capture("same-en", 360, 1f, false, sameName = true)
        capture("same-zh", 320, 1.5f, true, sameName = true)
        capture("normal", 360, 1f, false)
        capture("large", 320, 1.5f, true)
        capture("largest", 320, 2f, false)
    }

    private fun capture(
        name: String,
        width: Int,
        scale: Float,
        dark: Boolean,
        sameName: Boolean = false,
    ) =
        runNativeCase("failure-$name.png", "failure-$name.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ComposerApiFixture())
            replace(app::chatService, fixture.service)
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
            val title = if (sameName) "Weekly 周报" else "Weekly 项目进度 / December"
            val computer = if (sameName) title else "Mac"
            fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
                mentionDevices(computer)
            }
            fixture.chats.interceptCommandPath(MentionCandidatesPath, "GET") {
                mentionArtifacts(title)
            }
            val draft = if (chinese) "请用 @$computer 更新" else "On @$computer update"
            val start = draft.indexOf('@')
            val mention =
                ComposerInlineMention(
                    start,
                    start + computer.length + 1,
                    ComposerMentionTarget.Computer(MentionDeviceId, computer),
                )
            fixture.drafts["/api/chat-drafts/composer"] =
                plainDraftDocument(draft, mentions = listOf(mention))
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

                    try {
                        text(R.string.chat_new_message).click()
                        check(
                            device.waitCondition {
                                readEditor()
                                    ?.contains(app.getString(R.string.inline_reference_computer)) ==
                                    true
                            },
                        ) {
                            "Expected a computer in the draft. Displayed ${readEditor()}"
                        }
                        scenario.onActivity {
                            val model =
                                checkNotNull(
                                        ViewModelProvider(it)[SessionModel::class.java]
                                            .uiState
                                            .value
                                            .ready,
                                    )
                                    .composer
                            model.selectDestination(
                                ComposerTarget(),
                                DraftSendDestination(CHAT_PROJECT),
                            )
                        }
                        val field = editor(enabled = true).visibleBounds
                        // At 200% the draft wraps. A center tap can land in the first line.
                        check(device.click(field.right - 16, field.bottom - 16))
                        awaitIme(scenario, true)
                        check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                        for (code in
                            listOf(
                                KeyEvent.KEYCODE_SPACE,
                                KeyEvent.KEYCODE_AT,
                                KeyEvent.KEYCODE_W,
                                KeyEvent.KEYCODE_E,
                                KeyEvent.KEYCODE_E,
                            )) {
                            check(device.pressKeyCode(code))
                        }
                        check(
                            device.waitCondition {
                                readEditor(requireFocus = true)?.endsWith(" @wee") == true
                            },
                        ) {
                            "Expected query at the end of the bound draft"
                        }
                        val detail =
                            app.getString(R.string.inline_reference_artifact) + " · Project chat"
                        val option =
                            app.getString(R.string.composer_mention_resource_item, title, detail)
                        if (computer == title) {
                            desc(
                                app.getString(
                                    R.string.composer_mention_resource_item,
                                    title,
                                    app.getString(R.string.inline_reference_computer),
                                ),
                            )
                        }
                        check(
                            device.waitCondition {
                                val row = findObject(app.pkgDesc(option))
                                row != null && row.visibleBounds.height() >= 96
                            },
                        ) {
                            "Artifact choice must have a full touch target"
                        }
                        snap("picker")
                        desc(option).click()
                        check(
                            device.waitCondition {
                                readEditor(requireFocus = true)
                                    ?.contains(app.getString(R.string.inline_reference_artifact)) ==
                                    true
                            },
                        ) {
                            "Expected focused editor with the selected artifact"
                        }
                        awaitIme(scenario, true)
                        val send =
                            app.pkgDesc(UiR.string.composer_send).clickable(true).enabled(true)
                        checkNotNull(device.waitObject(send))
                        check(fixture.inputs.isEmpty())
                        snap("edit")
                        checkNotNull(device.waitObject(send)).click()
                        check(device.waitCondition { fixture.inputs.isNotEmpty() })
                        val sent = fixture.inputs.values.single()
                        val parts =
                            sent
                                .getValue("userMessage")
                                .jsonObject
                                .getValue("parts")
                                .jsonArray
                                .map {
                                    it.jsonObject
                                }
                        check(
                            parts
                                .single { it.stringField("type") == "remote_device" }
                                .stringField("deviceId") == MentionDeviceId,
                        )
                        check(
                            parts
                                .single { it.stringField("type") == "artifact" }
                                .stringField("artifactId") == MentionArtifactId,
                        )
                        if (scenario.isImeVisible()) {
                            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                            awaitIme(scenario, false)
                        }
                        checkNotNull(
                            device.waitObject(
                                app.pkgSelector()
                                    .textContains(
                                        app.getString(R.string.inline_reference_artifact),
                                    ),
                            ),
                        )
                        snap("sent")
                    } catch (failure: Throwable) {
                        val nodes =
                            device.findObjects(app.pkgSelector()).mapNotNull {
                                it.contentDescription ?: it.text
                            }
                        android.util.Log.e("MentionCapture", "$name visible controls $nodes")
                        throw failure
                    }
                }
            }
        }
}
