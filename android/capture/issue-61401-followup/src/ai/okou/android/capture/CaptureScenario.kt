package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import ai.okou.android.preferences.MemberLocale
import android.app.LocaleManager
import android.app.UiModeManager
import android.os.Bundle
import android.os.LocaleList
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun editingDuringSend() =
        runNativeCase("handoff-failure.png", "handoff.xml") {
            prepare(dark = true)
            val prompt = "跟踪一下这几个 PR 的进展，等所有检查通过后整理一份更新"
            val fixture = autoClose(ComposerApiFixture())
            val input = "61401000-0000-4000-8000-000000000001"
            val reply = "有两个 PR 正在跑检查，另一个还在等待审阅。"
            fixture.chats.setChatHistory(
                promptEventWire(input, 1, "这几个 PR 现在进展如何？"),
                replyEventWire("61401000-0000-4000-8000-000000000002", 2, reply),
                completedEventWire("61401000-0000-4000-8000-000000000003", 3),
            )
            fixture.chats.followup = {
                """{"userEventId":"$input","followup":{"prompt":"$prompt","kind":"talk"},"status":"available"}"""
                    .toJsonResponse()
            }
            replace(app::chatService, fixture.workspace)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, createJournal("suggestion-"))
            val scenario = launchMainAndTrackReadyJobs(readyJobs = ::composerJobs)
            val nav = CaptureNavigation(instrumentation)
            nav.await(app.pkgText("Personal chat")).click()
            nav.await(app.pkgText(reply))
            var label = ""
            scenario.onActivity { label = it.getString(R.string.composer_accept_followup) }
            val use = app.pkgSelector().clickable(true).hasDescendant(app.pkgDesc(label))

            editor(enabled = true).click()
            awaitIme(scenario, true)
            nav.await(use) { it.isEnabled }
            editor(enabled = true).text = "整理进展"
            val button =
                nav.await(app.pkgDesc(UiR.string.composer_send).clickable(true)) { it.isEnabled }
                    .accessibilityNodeInfo
            val field = editor(enabled = true, requireFocus = true).accessibilityNodeInfo
            device.waitForIdle()
            val scale = 20f
            val draft = "请帮我核对所有待审阅的变更，列出每个项目的负责人、截止时间和待解决的问题。再按优先级整理一份简短的进展报告，标明下一次检查时间和需要跟进的具体事项。"
            val args =
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        draft,
                    )
                }
            ScreenCapture.recordVideo("handoff.mp4", animationDurationScale = scale) {
                val resume = CountDownLatch(1)
                val paste = CountDownLatch(1)
                // Register both callbacks before sending. Reentering ActivityScenario during
                // the animation would wait for the main thread to go idle.
                scenario.onActivity { activity ->
                    val decor = activity.window.decorView
                    decor.viewTreeObserver.addOnPreDrawListener(
                        object : ViewTreeObserver.OnPreDrawListener {
                            private var departed = false

                            override fun onPreDraw(): Boolean {
                                val editing = decor.findFocus()?.onCheckIsTextEditor() == true
                                if (!departed && !editing) {
                                    departed = true
                                    decor.postOnAnimationDelayed(
                                        { resume.countDown() },
                                        (55 * scale).toLong(),
                                    )
                                } else if (departed && editing) {
                                    decor.viewTreeObserver.removeOnPreDrawListener(this)
                                    decor.postOnAnimationDelayed(
                                        { paste.countDown() },
                                        (20 * scale).toLong(),
                                    )
                                }
                                return true
                            }
                        },
                    )
                }
                check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                check(resume.await(5, TimeUnit.SECONDS))
                check(field.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                check(paste.await(5, TimeUnit.SECONDS))
                check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                editor(enabled = true, requireFocus = true, expectedText = draft)
                device.assertGone(use)
                device.assertEventually { fixture.inputs.size == 1 }
                device.waitForIdle()
            }
        }

    private fun NativeCaseScope.prepare(dark: Boolean) {
        preserveAppState(clearPreferences = true)
        replace(app::initialPreferences, testPreferences().copy(locale = MemberLocale.ZH_HANS))
        preserveAuth().state.value = testAuthenticationState()
        val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val initial = mode.nightMode
        val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val language = locales.applicationLocales
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
        onCleanup { automation.dropShellPermissionIdentity() }
        onCleanup { mode.nightMode = initial }
        onCleanup { locales.applicationLocales = language }
        mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
        locales.applicationLocales = LocaleList.forLanguageTags("zh-Hans")
    }
}
