package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.app.UiModeManager
import android.content.res.Configuration
import android.graphics.Color
import android.view.ViewTreeObserver
import android.view.MotionEvent
import android.view.InputDevice
import android.os.SystemClock
import android.webkit.WebView
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun light() = capture(false)

    @Test fun dark() = capture(true)

    private fun capture(dark: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previous = app.chatService
        val prefs = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = mode.nightMode
        val fixture = ChatListApiFixture()
        val failures = mutableListOf<Throwable>()
        var scenario: ActivityScenario<MainActivity>? = null
        var job: Job? = null
        var observer: ViewTreeObserver.OnPreDrawListener? = null
        val seen = mutableSetOf<Int>()
        var peak = 0
        var drawn = 0
        val name = if (dark) "dark" else "light"
        fun await(predicate: () -> Boolean) {
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(value: UiDevice) = predicate()
                    },
                    15_000,
                ) == true,
            )
        }
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            await {
                (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            }
            fixture.commandResponse = { req ->
                if (req.requestUrl?.encodedPath == "/api/feature-switches/enabled")
                    jsonResponse("""{"enabled":["markdownHtmlPreview"]}""")
                else null
            }
            fixture.historyReply =
                (1..12).joinToString("\n\n") { n ->
                    val height = 145 + n % 3 * 45
                    val color = if (n <= 8) "#273678" else "#145764"
                    "**Preview $n**\n\n```html-preview\n" +
                        """<div style="border-radius:32px;background:$color;color:white;padding:24px;height:${height}px"><b>Quarterly volume · $n</b><br><svg viewBox="0 0 300 64"><path d="M0 42 L66 22 L150 41 L220 14 L300 8" stroke="#74e1c4" stroke-width="4" fill="none"/></svg></div>""" +
                        "\n```"
                }
            if (dark) fixture.historyReply = mixedReply
            android.util.Log.i("HtmlTiming", "entry $name")
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "html-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            val nav = ScreenshotNavigation(instrumentation)
            scenario.onActivity { host ->
                val root = host.window.decorView
                val listener = ViewTreeObserver.OnPreDrawListener {
                    var count = 0
                    for (view in root.allViews) if (view is WebView) {
                        seen.add(System.identityHashCode(view))
                        count++
                    }
                    peak = maxOf(peak, count)
                    drawn++
                    val frame = drawn
                    val start = android.os.SystemClock.elapsedRealtime()
                    android.util.Log.i("HtmlTiming", "pre $frame $start $count")
                    root.viewTreeObserver.registerFrameCommitCallback {
                        android.util.Log.i(
                            "HtmlTiming",
                            "commit $frame $start " + android.os.SystemClock.elapsedRealtime(),
                        )
                    }
                    true
                }
                observer = listener
                root.viewTreeObserver.addOnPreDrawListener(listener)
            }
            nav.await(By.pkg(app.packageName).text("Personal chat")).click()
            fun captureCards(file: String, older: Boolean = false) {
                var samples = 0
                var white = 0
                await {
                    val screen = takeScreenshot()
                    try {
                        samples++
                        if (
                            (1..9).all { i ->
                                (1..9).all { j ->
                                    screen.getPixel(
                                        screen.width * i / 10,
                                        screen.height * j / 10,
                                    ) == Color.WHITE
                                }
                            }
                        )
                            white++
                        (0 until screen.height step 8).count { y ->
                            val pixel = screen.getPixel(screen.width / 2, y)
                            if (dark) Color.red(pixel) in 21..25 && Color.green(pixel) in 19..23 && Color.blue(pixel) in 36..40
                            else if (older)
                                Color.red(pixel) in 36..42 &&
                                    Color.green(pixel) in 51..57 &&
                                    Color.blue(pixel) in 117..123
                            else
                                Color.red(pixel) in 17..23 &&
                                    Color.green(pixel) in 84..90 &&
                                    Color.blue(pixel) in 97..103
                        } > (if (dark) 10 else 35)
                    } finally {
                        screen.recycle()
                    }
                }
                var counts = ""
                scenario.onActivity { host ->
                    val views = host.window.decorView.allViews.filterIsInstance<WebView>().toList()
                    counts =
                        "$file attached=${views.size} peak=$peak seen=${seen.size} draws=$drawn sampled=$samples white=$white heights=${views.map { it.height }}"
                    check(views.size in 1..9 && peak < 12)
                }
                TestStorage().openOutputFile("$file-counts.txt").use {
                    it.write(counts.toByteArray())
                }
                android.util.Log.i("HtmlTiming", "capture $counts")
                ScreenshotCapture.capture(file)
            }
            captureCards("$name.png")
            if (!dark) {
                fun transcript() =
                    nav.await(By.pkg(app.packageName).scrollable(true)) {
                        it.visibleBounds.height() > device.displayHeight / 3
                    }
                val rect = transcript().visibleBounds
                val down = SystemClock.uptimeMillis()
                val x = rect.left + rect.width() * 0.26f
                val top = rect.top + rect.height() * 0.10f
                fun touch(action: Int, progress: Float) {
                    val y = top + rect.height() * 0.78f * progress
                    val motion = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                    motion.source = InputDevice.SOURCE_TOUCHSCREEN
                    try {
                        check(instrumentation.uiAutomation.injectInputEvent(motion, true))
                    } finally {
                        motion.recycle()
                    }
                }
                android.util.Log.i("HtmlTiming", "drag-start")
                touch(MotionEvent.ACTION_DOWN, 0f)
                try {
                    val start = SystemClock.uptimeMillis()
                    var step = 0f
                    while (step < 1f) {
                        step = ((SystemClock.uptimeMillis() - start) / 4400f).coerceAtMost(1f)
                        touch(MotionEvent.ACTION_MOVE, step)
                    }
                    android.util.Log.i("HtmlTiming", "capture dragging")
                    ScreenshotCapture.capture("dragging.png")
                } finally {
                    touch(MotionEvent.ACTION_UP, 1f)
                    android.util.Log.i("HtmlTiming", "drag-end")
                }
                device.waitForIdle()
                ScreenshotCapture.capture("released.png")
                for (round in 1..2) {
                    android.util.Log.i("HtmlTiming", "fling-up $round")
                    transcript().fling(Direction.UP, 10000)
                    captureCards("scrolled$round.png", older = true)
                    // The default bottom center start intersects the floating jump action.
                    val returning = transcript()
                    val bounds = returning.visibleBounds
                    returning.setGestureMargins(
                        bounds.width() / 10,
                        bounds.height() / 10,
                        bounds.width() / 3,
                        bounds.height() / 4,
                    )
                    android.util.Log.i("HtmlTiming", "fling-down $round")
                    returning.fling(Direction.DOWN, 14000)
                    captureCards("returned$round.png")
                }
            }
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure-$name.png")
                TestStorage().openOutputFile("failure-$name.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    {
                        scenario?.onActivity { activity ->
                            observer?.let {
                                activity.window.decorView.viewTreeObserver.removeOnPreDrawListener(
                                    it,
                                )
                            }
                            job =
                                ViewModelProvider(activity)[SessionModel::class.java]
                                    .uiState
                                    .value
                                    .ready
                                    ?.chats
                                    ?.viewModelScope
                                    ?.coroutineContext
                                    ?.get(Job)
                        }
                    },
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { job?.join() } } },
                    { fixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(prefs) },
                    { app.chatService = previous },
                    { auth.state.value = previousAuth },
                    { mode.nightMode = nightMode },
                    { instrumentation.uiAutomation.dropShellPermissionIdentity() },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

private const val mixedReply = """**Preview 1**

```html-preview
<div style="font-family:system-ui;background:#fff;color:#202124;border:1px solid #e4e5e7;border-radius:18px;padding:20px;font-size:14px">
<div style="display:flex;justify-content:space-between;font-weight:650;gap:12px"><span>全球 AI 编程团队客户调研</span><span style="color:#27866a">65%</span></div>
<div style="height:5px;background:#eee;border-radius:6px;margin:14px 0 22px"><div style="width:65%;height:5px;background:#409c80;border-radius:6px"></div></div>
<div style="line-height:2.7;color:#969696">
<div><span style="color:#26966e">✓　</span>确定目标客户的筛选条件</div>
<div><span style="color:#26966e">✓　</span>搜索 20 个市场的潜在客户</div>
<div style="color:#222"><span style="color:#4285f4">◉　</span>核实研发团队规模和 AI 采购预算</div>
<div>○　整理客户名单并进行优先级排序</div>
<div>○　生成最终调研报告</div>
</div>
<div style="border-top:1px solid #eee;margin-top:18px;padding-top:16px;color:#888;font-size:12px">CONNECTORS</div>
<div style="display:flex;gap:6px;flex-wrap:wrap;margin:12px 0 22px"><span style="padding:7px;background:#f4f4f5;border-radius:7px">⌕ Web Search</span><span style="padding:7px;background:#f4f4f5;border-radius:7px">in LinkedIn</span><span style="padding:7px;background:#f4f4f5;border-radius:7px">◈ Apollo</span><span style="padding:7px;background:#f4f4f5;border-radius:7px">◎ Drive</span></div>
<div style="color:#888;font-size:12px">COMPUTE</div>
<div style="display:flex;justify-content:space-between;margin:14px 0">☁ Okou Cloud <span style="color:#999">正在处理数据</span></div>
<div style="display:flex;justify-content:space-between">▣ MacBook Pro <span style="color:#999">正在浏览网页</span></div>
<div style="color:#888;font-size:12px;margin-top:24px">ARTIFACTS</div>
<div style="display:flex;justify-content:space-between;margin:14px 0"><span><b style="color:#27866a">X</b>　潜在客户名单.xlsx</span><span style="color:#999">更新中</span></div>
<div style="display:flex;justify-content:space-between"><span><b style="color:#3371c7">W</b>　全球客户调研报告.docx</span><span style="color:#999">生成中</span></div>
</div>
```

**Preview 2**

```html-preview
<div style="background:#101e32;color:#fff;border-radius:20px;padding:22px;font-family:system-ui">
<div style="color:#9caec4;font-size:13px">Monthly recurring revenue</div>
<div style="font-size:34px;font-weight:700;margin:6px 0">$128,640</div>
<div style="color:#56e4b0;font-size:14px">↗ 24.8% <span style="color:#94a5bc">较上月</span></div>
<svg viewBox="0 0 320 165" style="width:100%;display:block;margin-top:16px">
<defs><linearGradient id="rev" x1="0" x2="0" y1="0" y2="1"><stop stop-color="#45d9ad" stop-opacity=".35"/><stop offset="1" stop-color="#45d9ad" stop-opacity="0"/></linearGradient></defs>
<path d="M0 30H320M0 70H320M0 110H320M0 150H320" stroke="#2b3b50" stroke-dasharray="4 4"/>
<path d="M0 132L18 125L36 130L54 98L72 109L90 85L108 94L126 78L144 82L162 58L180 64L198 44L216 53L234 38L252 42L270 23L288 31L308 12V155H0Z" fill="url(#rev)"/>
<path d="M0 132L18 125L36 130L54 98L72 109L90 85L108 94L126 78L144 82L162 58L180 64L198 44L216 53L234 38L252 42L270 23L288 31L308 12" fill="none" stroke="#58e5bc" stroke-width="3" stroke-linejoin="round"/>
<circle cx="308" cy="12" r="5" fill="#58e5bc" stroke="#fff" stroke-width="2"/>
</svg>
<div style="display:flex;justify-content:space-between;color:#91a5bd;font-size:11px"><span>JAN</span><span>MAR</span><span>MAY</span><span>JUL</span><span>SEP</span><span>NOV</span></div>
</div>
```

**Preview 3**

```html-preview
<div style="display:grid;grid-template-columns:1fr 1fr;gap:10px;font-family:system-ui;color:#202632">
<div style="background:#e8f4ed;border-radius:16px;padding:17px"><div style="font-size:13px;color:#537361">活跃用户</div><div style="font-size:25px;font-weight:700;margin:7px 0">32,841</div><div style="color:#248258;font-size:13px">↗ 18.6%</div></div>
<div style="background:#eaf0fc;border-radius:16px;padding:17px"><div style="font-size:13px;color:#576c92">新增注册</div><div style="font-size:25px;font-weight:700;margin:7px 0">2,156</div><div style="color:#3775d4;font-size:13px">↗ 12.3%</div></div>
<div style="background:#f3edfc;border-radius:16px;padding:17px"><div style="font-size:13px;color:#785c98">付费转化</div><div style="font-size:25px;font-weight:700;margin:7px 0">8.42%</div><div style="color:#8b5bd2;font-size:13px">↗ 1.2 pp</div></div>
<div style="background:#fff1e3;border-radius:16px;padding:17px"><div style="font-size:13px;color:#946d48">平均获客成本</div><div style="font-size:25px;font-weight:700;margin:7px 0">$12.80</div><div style="color:#b26727;font-size:13px">↘ 6.4%</div></div>
</div>
```

**Preview 4**

```html-preview
<div style="background:#fff;border:1px solid #e6e6e6;border-radius:18px;padding:20px;color:#222;font-family:system-ui">
<b>新增用户来源</b>
<div style="display:flex;flex-wrap:wrap;align-items:center;justify-content:space-around;gap:16px;margin:20px 0 8px">
<svg viewBox="0 0 180 180" style="width:46%;min-width:128px;max-width:190px">
<g transform="rotate(-90 90 90)" fill="none" stroke-width="22">
<circle cx="90" cy="90" r="68" stroke="#f2f2f3"/>
<circle cx="90" cy="90" r="68" stroke="#4268df" stroke-dasharray="177 428"/>
<circle cx="90" cy="90" r="68" stroke="#50bfa2" stroke-dasharray="116 428" stroke-dashoffset="-180"/>
<circle cx="90" cy="90" r="68" stroke="#f1bd58" stroke-dasharray="74 428" stroke-dashoffset="-299"/>
<circle cx="90" cy="90" r="68" stroke="#ae91e3" stroke-dasharray="48 428" stroke-dashoffset="-376"/>
</g>
<text x="90" y="88" text-anchor="middle" font-size="24" font-weight="700" fill="#222">8,420</text>
<text x="90" y="108" text-anchor="middle" font-size="12" fill="#999">总用户数</text>
</svg>
<div style="font-size:13px;line-height:2.6">
<div><span style="color:#4268df">●</span> 自然搜索　42%</div>
<div><span style="color:#50bfa2">●</span> 社交媒体　28%</div>
<div><span style="color:#f1bd58">●</span> 付费广告　18%</div>
<div><span style="color:#ae91e3">●</span> 其他渠道　12%</div>
</div></div></div>
```

**Preview 5**

```html-preview
<div style="background:#fafafa;border:1px solid #e6e6e6;border-radius:20px;padding:18px;color:#252525;font-family:system-ui">
<div style="display:flex;justify-content:space-between;align-items:center"><b style="font-size:20px">12 月</b><span style="color:#888;font-size:13px">2026</span></div>
<div style="display:grid;grid-template-columns:repeat(7,1fr);text-align:center;gap:3px;font-size:12px;margin:18px 0">
<div style="padding:10px 0">一<br><b>14</b></div><div style="padding:10px 0">二<br><b>15</b></div><div style="padding:10px 0;background:#202124;color:white;border-radius:12px">三<br><b>16</b></div><div style="padding:10px 0">四<br><b>17</b></div><div style="padding:10px 0">五<br><b>18</b></div><div style="padding:10px 0;color:#aaa">六<br><b>19</b></div><div style="padding:10px 0;color:#aaa">日<br><b>20</b></div>
</div>
<div style="font-size:13px;display:grid;grid-template-columns:48px 1fr;gap:12px 8px">
<span style="color:#888">09:00</span><div style="padding:12px;background:#e1ecff;border-left:3px solid #4f82da;border-radius:6px"><b>每日站会</b><br><span style="color:#56729e">09:00 — 09:30</span></div>
<span style="color:#888">10:00</span><div style="padding:16px 12px;background:#e4f3e9;border-left:3px solid #49a16a;border-radius:6px"><b>Android 性能评审</b><br><span style="color:#568066">10:00 — 11:30</span><div style="margin-top:12px">会议室 A · 6 人参加</div></div>
<span style="color:#888">12:00</span><div style="padding:10px;border-top:1px dashed #ddd;color:#999">午间休息</div>
<span style="color:#888">14:00</span><div style="padding:18px 12px;background:#eee5fc;border-left:3px solid #9661d6;border-radius:6px"><b>产品设计讨论</b><br><span style="color:#7b5ca2">14:00 — 15:30</span><div style="margin-top:12px">聊天页面与富文本渲染</div></div>
<span style="color:#888">16:00</span><div style="padding:12px;background:#fff0d9;border-left:3px solid #de993e;border-radius:6px"><b>版本发布检查</b><br><span style="color:#a17940">16:00 — 16:45</span></div>
<span style="color:#888">18:00</span><div style="padding:12px;background:#e9e9eb;border-left:3px solid #999;border-radius:6px"><b>本日工作总结</b></div>
</div></div>
```

**Preview 6**

```html-preview
<div style="background:#111411;border:1px solid #303a32;border-radius:16px;padding:20px;color:#d5e5d9;font-family:monospace;font-size:13px">
<div style="display:flex;align-items:center;gap:6px;margin-bottom:20px"><span style="color:#f17e79">●</span><span style="color:#e7be62">●</span><span style="color:#66c48a">●</span><span style="margin-left:10px;color:#87988b">system monitor</span></div>
<div style="color:#69e99a;font-size:17px;margin-bottom:20px">● All systems operational</div>
<div>CPU　 34%</div><div style="height:8px;background:#303a32;margin:8px 0 18px;border-radius:3px"><div style="background:#6be298;width:34%;height:100%;border-radius:3px"></div></div>
<div>RAM　 68%</div><div style="height:8px;background:#303a32;margin:8px 0 18px;border-radius:3px"><div style="background:#e9c566;width:68%;height:100%;border-radius:3px"></div></div>
<div>DISK　42%</div><div style="height:8px;background:#303a32;margin:8px 0 18px;border-radius:3px"><div style="background:#70a7fa;width:42%;height:100%;border-radius:3px"></div></div>
<div style="border-top:1px solid #303a32;padding-top:14px;line-height:2;color:#94ad9b">
<div>12:04:11　<span style="color:#69e99a">OK</span>　API Gateway</div>
<div>12:04:12　<span style="color:#69e99a">OK</span>　Database</div>
<div>12:04:13　<span style="color:#69e99a">OK</span>　Worker Pool</div>
<div>12:04:14　<span style="color:#69e99a">OK</span>　Storage</div>
</div></div>
```

**Preview 7**

```html-preview
<div style="padding:18px;background:#fff;border:1px solid #e8e8e8;border-radius:18px;color:#222;font-family:system-ui">
<b>每周请求量</b>
<div style="font-size:12px;color:#888;margin:10px 0"><span style="color:#6654d9">●</span> 本周　<span style="color:#c9c1f6">●</span> 上周　单位：万次</div>
<svg viewBox="0 0 320 210" style="display:block;width:100%">
<g stroke="#eee"><path d="M28 20H315M28 60H315M28 100H315M28 140H315M28 180H315"/></g>
<g font-size="10" fill="#999"><text x="3" y="24">80</text><text x="3" y="64">60</text><text x="3" y="104">40</text><text x="3" y="144">20</text><text x="10" y="184">0</text></g>
<g fill="#c9c1f6">
<rect x="34" y="94" width="14" height="86" rx="4"/><rect x="75" y="74" width="14" height="106" rx="4"/><rect x="116" y="102" width="14" height="78" rx="4"/><rect x="157" y="62" width="14" height="118" rx="4"/><rect x="198" y="80" width="14" height="100" rx="4"/><rect x="239" y="118" width="14" height="62" rx="4"/><rect x="280" y="128" width="14" height="52" rx="4"/>
</g>
<g fill="#6654d9">
<rect x="50" y="64" width="14" height="116" rx="4"/><rect x="91" y="44" width="14" height="136" rx="4"/><rect x="132" y="68" width="14" height="112" rx="4"/><rect x="173" y="26" width="14" height="154" rx="4"/><rect x="214" y="48" width="14" height="132" rx="4"/><rect x="255" y="88" width="14" height="92" rx="4"/><rect x="296" y="110" width="14" height="70" rx="4"/>
</g>
<g fill="#777" font-size="11" text-anchor="middle"><text x="49" y="200">一</text><text x="90" y="200">二</text><text x="131" y="200">三</text><text x="172" y="200">四</text><text x="213" y="200">五</text><text x="254" y="200">六</text><text x="295" y="200">日</text></g>
</svg></div>
```

**Preview 8**

```html-preview
<div style="background:#fff;border:1px solid #e6e6e6;border-radius:16px;overflow:hidden;color:#222;font-family:system-ui">
<div style="padding:18px;font-weight:650">重点客户跟进 <span style="font-size:12px;color:#888;font-weight:400">12 家</span></div>
<table style="border-collapse:collapse;width:100%;font-size:12px;text-align:left">
<thead style="background:#f5f6f8;color:#777"><tr><th style="padding:12px">公司</th><th>地区</th><th>人数</th><th>状态</th></tr></thead>
<tbody>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Northstar</td><td>美国</td><td>320</td><td style="color:#24875c">已联系</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Bluewave</td><td>英国</td><td>186</td><td style="color:#cb8936">跟进中</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Orbit</td><td>德国</td><td>540</td><td style="color:#24875c">已联系</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Vertex</td><td>法国</td><td>208</td><td style="color:#777">待核实</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Evergreen</td><td>日本</td><td>132</td><td style="color:#cb8936">跟进中</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Atlas</td><td>加拿大</td><td>760</td><td style="color:#24875c">已联系</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Horizon</td><td>澳洲</td><td>264</td><td style="color:#777">待核实</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Cobalt</td><td>美国</td><td>480</td><td style="color:#24875c">已联系</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Summit</td><td>荷兰</td><td>192</td><td style="color:#cb8936">跟进中</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Pioneer</td><td>新加坡</td><td>368</td><td style="color:#777">待核实</td></tr>
<tr style="border-bottom:1px solid #eee"><td style="padding:14px 12px">Arcadia</td><td>韩国</td><td>145</td><td style="color:#24875c">已联系</td></tr>
<tr><td style="padding:14px 12px">Nova</td><td>瑞典</td><td>285</td><td style="color:#cb8936">跟进中</td></tr>
</tbody></table></div>
```

**Preview 9**

```html-preview
<div style="background:linear-gradient(145deg,#306bc2,#77b5ea 65%,#accfea);border-radius:22px;padding:22px;color:white;font-family:system-ui">
<div style="display:flex;justify-content:space-between;align-items:center"><span style="font-size:19px;font-weight:600">上海</span><span style="font-size:12px">12 月 16 日 · 周三</span></div>
<div style="display:flex;align-items:center;justify-content:space-between;margin:12px 0">
<div><div style="font-weight:250;font-size:62px;line-height:1.2">12°</div><div>多云　↑ 15°　↓ 6°</div></div>
<svg viewBox="0 0 130 110" style="width:40%;max-width:150px">
<circle cx="83" cy="40" r="29" fill="#ffe6a1"/>
<circle cx="83" cy="40" r="37" fill="#fff4ca" opacity=".2"/>
<path d="M29 90C2 90 1 55 24 52C28 21 73 20 80 51C112 40 128 89 98 90Z" fill="white" opacity=".94"/>
</svg></div>
<div style="background:#ffffff24;border-radius:15px;padding:16px 8px;display:flex;justify-content:space-around;text-align:center;font-size:12px;line-height:2.2">
<div>现在<br>☁<br>12°</div><div>14时<br>☀<br>14°</div><div>16时<br>☀<br>15°</div><div>18时<br>☁<br>11°</div><div>20时<br>☾<br>9°</div><div>22时<br>☾<br>8°</div>
</div></div>
```

**Preview 10**

```html-preview
<div style="background:#f8f9fc;border:1px solid #e4e7ed;border-radius:18px;padding:16px;font-family:system-ui;color:#253045">
<b>请求处理链路</b>
<svg viewBox="0 0 320 360" style="width:100%;display:block;margin-top:12px">
<g fill="none" stroke="#a4b1c8" stroke-width="1.6">
<path d="M160 46V78M160 122V149H55V175M160 149V175M160 149H265V175M55 220V248H265V220M160 220V282"/>
</g>
<g fill="#a4b1c8"><path d="M155 73L160 80L165 73Z"/><path d="M50 169L55 176L60 169Z"/><path d="M155 169L160 176L165 169Z"/><path d="M260 169L265 176L270 169Z"/><path d="M155 276L160 283L165 276Z"/></g>
<rect x="85" y="4" width="150" height="42" rx="10" fill="#253b62"/>
<rect x="85" y="80" width="150" height="42" rx="10" fill="#e2eafa" stroke="#8ba7df"/>
<rect x="7" y="177" width="96" height="43" rx="9" fill="#e1f3e8" stroke="#8fcda6"/>
<rect x="112" y="177" width="96" height="43" rx="9" fill="#eee4fc" stroke="#c0a2e7"/>
<rect x="217" y="177" width="96" height="43" rx="9" fill="#fdf0db" stroke="#e2bd83"/>
<rect x="85" y="284" width="150" height="48" rx="10" fill="#253b62"/>
<g text-anchor="middle" font-size="13" font-weight="600" fill="#253b62">
<text x="160" y="30" fill="#fff">Android Client</text>
<text x="160" y="106">API Gateway</text>
<text x="55" y="203">Auth</text>
<text x="160" y="203">Scheduler</text>
<text x="265" y="203">Storage</text>
<text x="160" y="313" fill="#fff">Runner Pool</text>
</g>
<g font-size="10" fill="#8390a5"><text x="172" y="66">HTTPS</text><text x="172" y="269">Dispatch</text></g>
</svg></div>
```

**Preview 11**

```html-preview
<div style="border-radius:20px;overflow:hidden;background:#fff;border:1px solid #e6e6e6;font-family:system-ui;color:#282824">
<div style="padding:24px;background:linear-gradient(120deg,#254c42,#52866e);color:#fff">
<div style="letter-spacing:4px;font-size:11px;opacity:.7">DAY 01 · KYOTO</div>
<div style="font-size:27px;font-weight:700;margin:8px 0">京都一日漫游</div>
<div style="font-size:13px;opacity:.8">5 个目的地 · 约 8 公里 · 10 小时</div>
</div>
<div style="padding:22px">
<div style="border-left:2px solid #ceded4;padding-left:20px;margin-left:6px;font-size:14px">
<div style="position:relative;padding-bottom:28px"><span style="position:absolute;left:-27px;top:4px;width:12px;height:12px;background:#41795e;border-radius:50%"></span><div style="color:#55876c;font-size:12px">08:00 — 09:30</div><b style="font-size:17px">清水寺</b><div style="color:#777;margin-top:6px">趁清晨人少，从松原通上山，欣赏京都市区的全景。</div><div style="margin-top:10px;color:#999;font-size:12px">步行 12 分钟 ↓</div></div>
<div style="position:relative;padding-bottom:28px"><span style="position:absolute;left:-27px;top:4px;width:12px;height:12px;background:#41795e;border-radius:50%"></span><div style="color:#55876c;font-size:12px">09:45 — 11:30</div><b style="font-size:17px">二年坂 · 三年坂</b><div style="color:#777;margin-top:6px">沿着石板路散步，探访传统木屋和陶器小店。</div><div style="margin-top:10px;color:#999;font-size:12px">步行 15 分钟 ↓</div></div>
<div style="position:relative;padding-bottom:28px"><span style="position:absolute;left:-27px;top:4px;width:12px;height:12px;background:#41795e;border-radius:50%"></span><div style="color:#55876c;font-size:12px">12:00 — 13:30</div><b style="font-size:17px">祇园午餐</b><div style="color:#777;margin-top:6px">安排一家安静的日式料理店，稍作休息。</div><div style="background:#f1f6f2;color:#487156;border-radius:8px;padding:10px;margin-top:12px">预算　¥3,000 — ¥5,000 日元</div></div>
<div style="position:relative;padding-bottom:28px"><span style="position:absolute;left:-27px;top:4px;width:12px;height:12px;background:#41795e;border-radius:50%"></span><div style="color:#55876c;font-size:12px">14:00 — 16:00</div><b style="font-size:17px">建仁寺</b><div style="color:#777;margin-top:6px">慢慢欣赏庭院、枯山水与双龙图。</div><div style="margin-top:10px;color:#999;font-size:12px">步行 18 分钟 ↓</div></div>
<div style="position:relative"><span style="position:absolute;left:-27px;top:4px;width:12px;height:12px;background:#41795e;border-radius:50%"></span><div style="color:#55876c;font-size:12px">16:30 — 18:00</div><b style="font-size:17px">鸭川散步</b><div style="color:#777;margin-top:6px">沿河岸散步，在日落前抵达四条大桥。</div></div>
</div></div></div>
```

**Preview 12**

```html-preview
<div style="background:#171526;border-radius:22px;overflow:hidden;color:#fff;font-family:system-ui">
<div style="padding:24px 22px 4px">
<div style="color:#b5a9dd;font-size:11px;letter-spacing:3px">PERFORMANCE TEST</div>
<div style="font-size:28px;font-weight:700;margin:8px 0">12 / 12</div>
<div style="color:#bcb7d1;font-size:14px">已到达测试列表底部</div>
</div>
<svg viewBox="0 0 340 200" style="display:block;width:100%">
<defs>
<linearGradient id="wave1" x1="0" y1="0" x2="1" y2="1"><stop stop-color="#9e7af7"/><stop offset="1" stop-color="#4735a1"/></linearGradient>
<linearGradient id="wave2" x1="0" y1="0" x2="1" y2="1"><stop stop-color="#74d9ef"/><stop offset="1" stop-color="#6844d2"/></linearGradient>
<radialGradient id="moon"><stop stop-color="#fff9e8"/><stop offset="1" stop-color="#f2abdb"/></radialGradient>
</defs>
<circle cx="250" cy="74" r="58" fill="#d69afa" opacity=".05"/>
<circle cx="250" cy="74" r="47" fill="#d69afa" opacity=".1"/>
<circle cx="250" cy="74" r="35" fill="url(#moon)"/>
<g fill="#fff"><circle cx="23" cy="55" r="1.4"/><circle cx="68" cy="23" r="1"/><circle cx="100" cy="77" r="1.5"/><circle cx="153" cy="31" r="1.4"/><circle cx="185" cy="57" r="1"/><circle cx="304" cy="43" r="1.6"/><circle cx="320" cy="98" r="1"/><circle cx="126" cy="11" r="1"/></g>
<path d="M0 110Q50 70 100 105T200 100T340 80V200H0Z" fill="url(#wave1)" opacity=".7"/>
<path d="M0 124Q45 90 92 119T180 127T260 100T340 115V200H0Z" fill="url(#wave2)" opacity=".65"/>
<path d="M0 147C60 115 85 170 145 139S250 113 340 151V200H0Z" fill="#6551bf"/>
<path d="M0 160C55 135 105 190 165 160S285 130 340 166V200H0Z" fill="#46368c"/>
<path d="M0 181Q55 159 113 180T220 173T340 182V200H0Z" fill="#30265e"/>
<g stroke="#efeaff" opacity=".3" fill="none"><path d="M0 124Q45 90 92 119T180 127T260 100T340 115"/><path d="M0 147C60 115 85 170 145 139S250 113 340 151"/></g>
</svg></div>
```"""
