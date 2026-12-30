package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import ai.okou.android.preferences.MemberLocale
import android.app.LocaleManager
import android.app.UiModeManager
import android.os.Bundle
import android.os.LocaleList
import android.view.KeyEvent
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
    fun darkConversation() =
        runNativeCase("dark-failure.png", "dark.xml") {
            prepare(dark = true)
            review("跟踪一下这几个 PR 的进展，等所有检查通过后整理一份更新", video = true)
        }

    @Test
    fun typingDuringOpening() =
        runNativeCase("typing-failure.png", "typing.xml") {
            prepare(dark = true)
            review("跟踪一下这几个 PR 的进展，等所有检查通过后整理一份更新", video = true, typing = true)
        }

    @Test
    fun multilineInputDuringOpening() =
        runNativeCase("bulk-failure.png", "bulk.xml") {
            prepare(dark = true)
            review("跟踪一下这几个 PR 的进展，等所有检查通过后整理一份更新", video = true, bulk = true)
        }

    @Test
    fun editingDuringSend() =
        runNativeCase("resume-failure.png", "resume.xml") {
            prepare(dark = true)
            review("跟踪一下这几个 PR 的进展，等所有检查通过后整理一份更新", video = true, resume = true)
        }

    @Test
    fun suggestionDuringFolding() =
        runNativeCase("late-failure.png", "late.xml") {
            prepare(dark = true)
            review("跟踪一下这几个 PR 的进展，等所有检查通过后整理一份更新", video = true, late = true)
        }

    @Test
    fun keyboardAcceptance() =
        runNativeCase("key-failure.png", "key.xml") {
            prepare(dark = true)
            review("跟踪一下这几个 PR 的进展，等所有检查通过后整理一份更新", video = true, keyboard = true)
        }

    @Test
    fun enlargedConversation() =
        runNativeCase("large-failure.png", "large.xml") {
            prepare(dark = false)
            withDisplayOverrides(size = "960x2400", density = 480, fontScale = "1.5") {
                review("跟踪一下这几个 PR 的进展", video = false)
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

    private fun NativeCaseScope.review(
        prompt: String,
        video: Boolean,
        typing: Boolean = false,
        bulk: Boolean = false,
        resume: Boolean = false,
        late: Boolean = false,
        keyboard: Boolean = false,
    ) {
        val fixture = autoClose(ComposerApiFixture())
        val input = "61401000-0000-4000-8000-000000000001"
        val reply = "有两个 PR 正在跑检查，另一个还在等待审阅。"
        fixture.chats.setChatHistory(
            promptEventWire(input, 1, "这几个 PR 现在进展如何？"),
            replyEventWire("61401000-0000-4000-8000-000000000002", 2, reply),
            completedEventWire("61401000-0000-4000-8000-000000000003", 3),
        )
        val requested = CountDownLatch(1)
        val deliver = CountDownLatch(if (late) 1 else 0)
        onCleanup { deliver.countDown() }
        fixture.chats.followup = {
            requested.countDown()
            deliver.await()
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
        fun open() {
            editor(enabled = true).click()
            awaitIme(scenario, true)
            nav.await(use) { it.isEnabled }
            device.waitForIdle()
        }
        fun close() {
            device.pressBackKey()
            awaitIme(scenario, false)
            device.assertGone(use)
            check(editor(enabled = true).text.isNullOrEmpty())
            device.waitForIdle()
        }
        if (late) {
            check(requested.await(10, TimeUnit.SECONDS))
            editor(enabled = true).click()
            awaitIme(scenario, true)
            device.assertGone(use)
            device.waitForIdle()
            val scale = 15f
            ScreenCapture.recordVideo("late.mp4", animationDurationScale = scale) {
                scenario.onActivity { activity ->
                    val decor = activity.window.decorView
                    val listener =
                        object : ViewTreeObserver.OnPreDrawListener {
                            override fun onPreDraw(): Boolean {
                                if (decor.findFocus()?.onCheckIsTextEditor() == true) return true
                                decor.viewTreeObserver.removeOnPreDrawListener(this)
                                decor.postOnAnimationDelayed(
                                    { deliver.countDown() },
                                    (60 * scale).toLong(),
                                )
                                return true
                            }
                        }
                    decor.viewTreeObserver.addOnPreDrawListener(listener)
                }
                close()
                check(deliver.await(5, TimeUnit.SECONDS))
                check(fixture.inputs.isEmpty())
            }
            open()
            return
        }
        open()
        if (keyboard) {
            onCleanup { instrumentation.resetInTouchMode() }
            instrumentation.setInTouchMode(false)
            val button = nav.await(use) { it.accessibilityNodeInfo.isFocusable }
            check(button.accessibilityNodeInfo.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
            nav.await(use) { it.accessibilityNodeInfo.isFocused }
            device.waitForIdle()
            check(editor(enabled = true).text.isNullOrEmpty())
            check(nav.await(use).accessibilityNodeInfo.isFocused)
            ScreenCapture.takeScreenshot("key-focus.png")
            check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
            editor(enabled = true, requireFocus = true, expectedText = prompt)
            device.assertGone(use)
            check(fixture.inputs.isEmpty())
            device.waitForIdle()
            ScreenCapture.takeScreenshot("key-accepted.png")
            return
        }
        if (!video) {
            ScreenCapture.takeScreenshot("narrow.png")
            return
        }
        if (!resume) close()
        if (bulk || resume) {
            val scale = 15f
            val draft = "请帮我核对所有待审阅的变更，列出每个项目的负责人、截止时间和待解决的问题。再按优先级整理一份简短的进展报告，标明下一次检查时间和需要跟进的具体事项。"
            val args =
                Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        draft,
                    )
                }
            if (resume) {
                editor(enabled = true).text = "整理进展"
                val send =
                    nav.await(app.pkgDesc(UiR.string.composer_send).clickable(true)) {
                        it.isEnabled
                    }
                val node = editor(enabled = true, requireFocus = true).accessibilityNodeInfo
                val button = send.accessibilityNodeInfo
                ScreenCapture.recordVideo("resume.mp4", animationDurationScale = scale) {
                    fun afterFrame(delay: Long) {
                        val ready = CountDownLatch(1)
                        scenario.onActivity {
                            it.window.decorView.postOnAnimationDelayed(
                                { ready.countDown() },
                                (delay * scale).toLong(),
                            )
                        }
                        check(ready.await(5, TimeUnit.SECONDS))
                    }
                    check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    afterFrame(75)
                    check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    afterFrame(25)
                    check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                    editor(enabled = true, requireFocus = true, expectedText = draft)
                    device.assertGone(use)
                    device.assertEventually { fixture.inputs.size == 1 }
                    device.waitForIdle()
                }
                return
            }
            ScreenCapture.recordVideo("bulk.mp4", animationDurationScale = scale) {
                val target = editor(enabled = true)
                val node = target.accessibilityNodeInfo
                val ready = CountDownLatch(1)
                scenario.onActivity { activity ->
                    val decor = activity.window.decorView
                    val listener =
                        object : ViewTreeObserver.OnPreDrawListener {
                            override fun onPreDraw(): Boolean {
                                if (decor.findFocus()?.onCheckIsTextEditor() != true) return true
                                decor.viewTreeObserver.removeOnPreDrawListener(this)
                                decor.postOnAnimationDelayed(
                                    { ready.countDown() },
                                    (95 * scale).toLong(),
                                )
                                return true
                            }
                        }
                    decor.viewTreeObserver.addOnPreDrawListener(listener)
                }
                target.click()
                check(ready.await(5, TimeUnit.SECONDS))
                check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                awaitIme(scenario, true)
                editor(enabled = true, requireFocus = true, expectedText = draft)
                device.assertGone(use)
                check(fixture.inputs.isEmpty())
                device.waitForIdle()
            }
            return
        }
        if (typing) {
            val scale = 15f
            ScreenCapture.recordVideo("typing.mp4", animationDurationScale = scale) {
                val target = editor(enabled = true)
                scenario.onActivity { activity ->
                    val decor = activity.window.decorView
                    // UI Automator waits for the window to settle. Instead, schedule a hardware
                    // key halfway through the slowed tween from the editor's first focused draw.
                    val listener =
                        object : ViewTreeObserver.OnPreDrawListener {
                            override fun onPreDraw(): Boolean {
                                if (decor.findFocus()?.onCheckIsTextEditor() != true) return true
                                decor.viewTreeObserver.removeOnPreDrawListener(this)
                                decor.postOnAnimationDelayed(
                                    {
                                        activity.dispatchKeyEvent(
                                            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_7),
                                        )
                                        activity.dispatchKeyEvent(
                                            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_7),
                                        )
                                    },
                                    (110 * scale).toLong(),
                                )
                                return true
                            }
                        }
                    decor.viewTreeObserver.addOnPreDrawListener(listener)
                }
                target.click()
                awaitIme(scenario, true)
                editor(enabled = true, requireFocus = true, expectedText = "7")
                device.assertGone(use)
                check(fixture.inputs.isEmpty())
                device.waitForIdle()
            }
            return
        }
        ScreenCapture.takeScreenshot("compact.png")
        ScreenCapture.recordVideo("followup.mp4", animationDurationScale = 5f) {
            open()
            close()
        }
        open()
        ScreenCapture.takeScreenshot("open.png")
        nav.await(use) { it.isEnabled }.click()
        editor(enabled = true, requireFocus = true, expectedText = prompt)
        device.assertGone(use)
        check(fixture.inputs.isEmpty())
        device.waitForIdle()
        ScreenCapture.takeScreenshot("accepted.png")
    }
}
