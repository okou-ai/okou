package ai.okou.android.capture

import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.widget.QuickCaptureWidgetSize
import ai.okou.android.widget.StatusChatsWidgetSize
import ai.okou.android.widget.StatusChatsWidgetSnapshot
import ai.okou.android.widget.WidgetChatRow
import ai.okou.android.widget.WidgetChatState
import ai.okou.android.widget.buildQuickCaptureLayout
import ai.okou.android.widget.buildStatusChatsLayout
import android.app.UiModeManager
import android.appwidget.AppWidgetHostView
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private var nextWidgetId = 1

    private val nowMillis: Long =
        Calendar.getInstance()
            .apply {
                set(2026, Calendar.DECEMBER, 17, 10, 30, 0)
                set(Calendar.MILLISECOND, 0)
            }
            .timeInMillis

    @Test
    fun captureHomeScreenWidgetsShortcutsAndQuickSettings() {
        val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val originalNightMode = mode.nightMode
        val previousQsTiles =
            device.executeShellCommand("settings get secure sysui_qs_tiles").trim()
        val failures = mutableListOf<Throwable>()
        var scenario: ActivityScenario<ComponentActivity>? = null

        fun closeScenario() {
            scenario?.close()
            scenario = null
        }

        fun setNightMode(night: Boolean) {
            val targetMode =
                if (night) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            val expectedMask =
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            mode.nightMode = targetMode
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(d: UiDevice): Boolean =
                            (app.resources.configuration.uiMode and
                                Configuration.UI_MODE_NIGHT_MASK) == expectedMask
                    },
                    10_000L,
                ) == true,
            ) {
                "Expected nightMode=$night to apply"
            }
        }

        fun renderAndCapture(
            fileName: String,
            dark: Boolean,
            buildContent: (ComponentActivity) -> Pair<View, ListView?>,
        ) {
            closeScenario()
            setNightMode(dark)
            val active = ActivityScenario.launch(ComponentActivity::class.java)
            scenario = active
            val settled = CountDownLatch(1)
            var listViewRef: ListView? = null
            active.onActivity { activity ->
                val barStyle =
                    if (dark) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    }
                activity.enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle,
                )
                val (content, listView) = buildContent(activity)
                listViewRef = listView
                activity.setContentView(content)
                content.post { content.post { settled.countDown() } }
            }
            check(settled.await(10, TimeUnit.SECONDS)) {
                "Showcase layout did not settle: $fileName"
            }
            val listView = listViewRef
            if (listView != null) {
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(d: UiDevice): Boolean {
                                var populated = false
                                instrumentation.runOnMainSync {
                                    populated = listView.childCount >= 3
                                }
                                return populated
                            }
                        },
                        10_000L,
                    ) == true,
                ) {
                    "Expected scrollable Status & Chats ListView rows to render for $fileName"
                }
            }
            instrumentation.waitForIdleSync()
            device.waitForIdle()
            ScreenCapture.takeScreenshot(fileName)
            closeScenario()
        }

        try {
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")

            val busySnapshot = sampleBusySnapshot()
            val quietSnapshot = sampleQuietSnapshot()
            val emptySnapshot =
                StatusChatsWidgetSnapshot(
                    userId = "user-capture",
                    workspaceId = "org-capture",
                    unreadCount = 0,
                    workingCount = 0,
                    updatedAtMillis = nowMillis,
                    chats = emptyList(),
                )

            // 1-2. Quick Capture Bar Widget (5 sizes) in Light and Dark mode.
            renderAndCapture("quick-capture-light.png", dark = false) { activity ->
                buildQuickCaptureShowcase(activity, dark = false) to null
            }
            renderAndCapture("quick-capture-dark.png", dark = true) { activity ->
                buildQuickCaptureShowcase(activity, dark = true) to null
            }

            // 3-4. Status & Chats Widget (2x2 busy/quiet, 4x2 busy, 4x3+ scrollable) in Light &
            // Dark.
            renderAndCapture("status-chats-light.png", dark = false) { activity ->
                buildStatusChatsShowcase(activity, dark = false, busySnapshot, quietSnapshot)
            }
            renderAndCapture("status-chats-dark.png", dark = true) { activity ->
                buildStatusChatsShowcase(activity, dark = true, busySnapshot, quietSnapshot)
            }

            // 5. Status & Chats edge states (quiet 4x2, empty workspace, signed-out privacy card).
            renderAndCapture("status-chats-states.png", dark = false) { activity ->
                buildStatusChatsStatesShowcase(activity, quietSnapshot, emptySnapshot) to null
            }

            // 6. Real Android 15 Quick Settings shade with Okou Chat & Okou Voice tiles.
            setNightMode(false)
            captureQuickSettingsTiles()

            // 7. Real Android 15 Launcher3 long-press App Shortcuts sheet (3 static + dynamic).
            captureLauncherAppShortcuts()
        } catch (error: Throwable) {
            failures += error
            try {
                TestStorage().openOutputFile("home-screen-failure-hierarchy.xml").use {
                    device.dumpWindowHierarchy(it)
                }
                takeScreenshot().writeToTestStorage("home-screen-failure.png")
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { closeScenario() },
                    { device.executeShellCommand("cmd statusbar collapse") },
                    {
                        device.executeShellCommand(
                            "cmd statusbar remove-tile ${app.packageName}/ai.okou.android.entry.OkouNewChatTileService",
                        )
                    },
                    {
                        device.executeShellCommand(
                            "cmd statusbar remove-tile ${app.packageName}/ai.okou.android.entry.OkouVoiceTileService",
                        )
                    },
                    {
                        if (previousQsTiles.isBlank() || previousQsTiles == "null") {
                            device.executeShellCommand("settings delete secure sysui_qs_tiles")
                        } else {
                            device.executeShellCommand(
                                "settings put secure sysui_qs_tiles \"$previousQsTiles\"",
                            )
                        }
                    },
                    { ShortcutManagerCompat.removeAllDynamicShortcuts(app) },
                    { device.pressHome() },
                    { mode.nightMode = originalNightMode },
                    { automation.dropShellPermissionIdentity() },
                )) {
                try {
                    cleanup()
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun buildQuickCaptureShowcase(activity: ComponentActivity, dark: Boolean): View {
        val root = createShowcaseRoot(activity, dark)
        val labelColor = if (dark) 0xFFD4C4B5.toInt() else 0xFF504539.toInt()
        val title =
            if (dark) {
                "Quick Capture Bar · Dark (API 35 Dynamic Color)"
            } else {
                "Quick Capture Bar · Light (API 35 Dynamic Color)"
            }
        root.addView(
            sectionHeader(activity, title, if (dark) Color.WHITE else 0xFF211A13.toInt()),
        )

        val sizes =
            listOf(
                Triple("2×1 Compact", QuickCaptureWidgetSize.Size2x1, 164 to 52),
                Triple("4×1 Default", QuickCaptureWidgetSize.Size4x1, 344 to 52),
                Triple("5×1 Wide", QuickCaptureWidgetSize.Size5x1, 376 to 52),
                Triple("2×2 Card", QuickCaptureWidgetSize.Size2x2, 176 to 116),
                Triple("4×2 Card", QuickCaptureWidgetSize.Size4x2, 344 to 124),
            )
        for ((caption, size, dims) in sizes) {
            root.addView(captionLabel(activity, caption, labelColor))
            val slot = widgetSlot(activity, dims.first, dims.second)
            val view = buildQuickCaptureLayout(activity, size).apply(activity, slot)
            slot.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            root.addView(slot)
        }
        return root
    }

    private fun buildStatusChatsShowcase(
        activity: ComponentActivity,
        dark: Boolean,
        busy: StatusChatsWidgetSnapshot,
        quiet: StatusChatsWidgetSnapshot,
    ): Pair<View, ListView?> {
        val root = createShowcaseRoot(activity, dark)
        val labelColor = if (dark) 0xFFD4C4B5.toInt() else 0xFF504539.toInt()
        val title =
            if (dark) {
                "Status & Chats · Dark (API 35 Dynamic Color)"
            } else {
                "Status & Chats · Light (API 35 Dynamic Color)"
            }
        root.addView(
            sectionHeader(activity, title, if (dark) Color.WHITE else 0xFF211A13.toInt()),
        )

        root.addView(captionLabel(activity, "2×2 Busy  /  2×2 Quiet", labelColor))
        val pairRow =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }
        val busySmallSlot = widgetSlot(activity, 174, 128)
        busySmallSlot.addView(
            buildStatusChatsLayout(activity, StatusChatsWidgetSize.Size2x2, busy, nowMillis)
                .apply(activity, busySmallSlot),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        pairRow.addView(busySmallSlot)

        val quietSmallSlot =
            widgetSlot(activity, 174, 128).apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(activity, 12)
            }
        quietSmallSlot.addView(
            buildStatusChatsLayout(activity, StatusChatsWidgetSize.Size2x2, quiet, nowMillis)
                .apply(activity, quietSmallSlot),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        pairRow.addView(quietSmallSlot)
        root.addView(pairRow)

        root.addView(
            captionLabel(activity, "4×2 Busy (Draft + Unread Dot + Running Ring)", labelColor),
        )
        val mediumSlot = widgetSlot(activity, 360, 164)
        mediumSlot.addView(
            buildStatusChatsLayout(activity, StatusChatsWidgetSize.Size4x2, busy, nowMillis)
                .apply(activity, mediumSlot),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(mediumSlot)

        root.addView(
            captionLabel(activity, "4×3+ Scrollable List (RemoteCollectionItems)", labelColor),
        )
        val largeSlot = widgetSlot(activity, 360, 232)
        val largeView =
            buildStatusChatsLayout(activity, StatusChatsWidgetSize.SizeLarge, busy, nowMillis)
                .apply(activity, largeSlot)
        largeSlot.addView(
            largeView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(largeSlot)
        return root to largeView.findViewById(R.id.widget_sc_list)
    }

    private fun buildStatusChatsStatesShowcase(
        activity: ComponentActivity,
        quiet: StatusChatsWidgetSnapshot,
        empty: StatusChatsWidgetSnapshot,
    ): View {
        val root = createShowcaseRoot(activity, dark = false)
        val labelColor = 0xFF504539.toInt()
        root.addView(
            sectionHeader(
                activity,
                "Status & Chats · Quiet, Empty & Signed-Out States",
                0xFF211A13.toInt(),
            ),
        )

        val entries =
            listOf(
                Triple("4×2 Quiet (Idle Timestamps)", quiet, 164),
                Triple("4×2 Empty Workspace", empty, 124),
                Triple("Signed Out (Privacy Placeholder)", null, 180),
            )
        for ((caption, snapshot, heightDp) in entries) {
            root.addView(captionLabel(activity, caption, labelColor))
            val slot = widgetSlot(activity, 360, heightDp)
            val view =
                buildStatusChatsLayout(
                        activity,
                        StatusChatsWidgetSize.Size4x2,
                        snapshot,
                        nowMillis,
                    )
                    .apply(activity, slot)
            slot.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            root.addView(slot)
        }
        return root
    }

    private fun captureQuickSettingsTiles() {
        val newChatTile = "${app.packageName}/ai.okou.android.entry.OkouNewChatTileService"
        val voiceTile = "${app.packageName}/ai.okou.android.entry.OkouVoiceTileService"
        device.executeShellCommand("cmd statusbar add-tile $newChatTile")
        device.executeShellCommand("cmd statusbar add-tile $voiceTile")
        device.executeShellCommand(
            "settings put secure sysui_qs_tiles custom($newChatTile),custom($voiceTile),wifi,bt,flashlight,dnd",
        )
        SystemClock.sleep(800L)
        device.executeShellCommand("cmd statusbar expand-settings")
        check(device.wait(Until.hasObject(By.text("Okou Chat")), 10_000L) == true) {
            "Expected Okou Chat Quick Settings tile to appear in shade"
        }
        check(device.wait(Until.hasObject(By.text("Okou Voice")), 5_000L) == true) {
            "Expected Okou Voice Quick Settings tile to appear in shade"
        }
        device.waitForIdle()
        ScreenCapture.takeScreenshot("quick-settings-tiles.png")
        device.executeShellCommand("cmd statusbar collapse")
        device.waitForIdle()
    }

    private fun captureLauncherAppShortcuts() {
        val identity =
            WorkspaceIdentity(
                apiOrigin = "https://api.okou.test",
                userId = "user-capture",
                sessionId = "session-capture",
                workspaceId = "org-capture",
            )
        val chatState =
            ChatListUiState(
                threads =
                    listOf(
                        ConfirmedChat(
                            id = "11111111-1111-4111-8111-111111111111",
                            projectId = null,
                            title = "Launch readiness review",
                            createdAt = "2026-12-17T10:25:00Z",
                            updatedAt = "2026-12-17T10:25:00Z",
                            sortAt = "2026-12-17T10:25:00Z",
                            pinnedAt = null,
                            archived = false,
                            muted = false,
                            hidden = false,
                            renamedAt = null,
                            pinOrder = null,
                        ),
                        ConfirmedChat(
                            id = "22222222-2222-4222-8222-222222222222",
                            projectId = null,
                            title = "CI latency audit",
                            createdAt = "2026-12-17T10:20:00Z",
                            updatedAt = "2026-12-17T10:20:00Z",
                            sortAt = "2026-12-17T10:20:00Z",
                            pinnedAt = null,
                            archived = false,
                            muted = false,
                            hidden = false,
                            renamedAt = null,
                            pinOrder = null,
                        ),
                    ),
                confirmedAt = nowMillis,
                indicators =
                    Indicators(
                        threads =
                            mapOf(
                                "11111111-1111-4111-8111-111111111111" to
                                    IndicatorsThreadsValue.UNREAD,
                                "22222222-2222-4222-8222-222222222222" to
                                    IndicatorsThreadsValue.ACTIVE,
                            ),
                        unreadAt =
                            mapOf(
                                "11111111-1111-4111-8111-111111111111" to "2026-12-17T10:26:00Z",
                            ),
                    ),
            )
        app.dynamicShortcuts.publish(identity, chatState)
        check(ShortcutManagerCompat.getDynamicShortcuts(app).isNotEmpty()) {
            "Expected dynamic shortcuts to be published"
        }

        device.pressHome()
        device.waitForIdle()
        val width = device.displayWidth
        val height = device.displayHeight
        device.swipe(
            width / 2,
            (height * 0.85f).roundToInt(),
            width / 2,
            (height * 0.20f).roundToInt(),
            15,
        )
        device.waitForIdle()

        var okouIcon: UiObject2? = findOkouLauncherIcon()
        if (okouIcon == null) {
            val scroller = device.findObject(By.scrollable(true))
            if (scroller != null) {
                repeat(5) {
                    if (okouIcon != null) return@repeat
                    scroller.scroll(Direction.DOWN, 0.7f)
                    device.waitForIdle()
                    okouIcon = findOkouLauncherIcon()
                }
            }
        }
        val icon = checkNotNull(okouIcon) { "Expected Okou Debug icon in launcher All Apps" }
        icon.longClick()
        check(
            device.wait(Until.hasObject(By.text("Start a new chat")), 8_000L) == true ||
                device.wait(Until.hasObject(By.text("New chat")), 2_000L) == true,
        ) {
            "Expected launcher App Shortcuts popup showing Start a new chat"
        }
        device.waitForIdle()
        ScreenCapture.takeScreenshot("app-shortcuts.png")
    }

    private fun findOkouLauncherIcon(): UiObject2? =
        device.findObject(By.text("Okou Debug"))
            ?: device.findObject(By.descContains("Okou Debug"))
            ?: device.findObject(By.textContains("Okou"))

    private fun sampleBusySnapshot(): StatusChatsWidgetSnapshot =
        StatusChatsWidgetSnapshot(
            userId = "user-capture",
            workspaceId = "org-capture",
            unreadCount = 1,
            workingCount = 1,
            updatedAtMillis = nowMillis,
            chats =
                listOf(
                    WidgetChatRow(
                        threadId = "11111111-1111-4111-8111-111111111111",
                        title = "Launch readiness review",
                        state = WidgetChatState.Unread,
                        hasDraft = true,
                        sortAtMillis = nowMillis - 2 * 60_000L,
                    ),
                    WidgetChatRow(
                        threadId = "22222222-2222-4222-8222-222222222222",
                        title = "CI latency audit",
                        state = WidgetChatState.Working,
                        hasDraft = false,
                        sortAtMillis = nowMillis - 5 * 60_000L,
                    ),
                    WidgetChatRow(
                        threadId = "33333333-3333-4333-8333-333333333333",
                        title = "Q4 design polish checklist",
                        state = WidgetChatState.Idle,
                        hasDraft = false,
                        sortAtMillis = nowMillis - 12 * 60_000L,
                    ),
                    WidgetChatRow(
                        threadId = "44444444-4444-4444-8444-444444444444",
                        title = "Android widget specs & tokens",
                        state = WidgetChatState.Idle,
                        hasDraft = true,
                        sortAtMillis = nowMillis - 45 * 60_000L,
                    ),
                    WidgetChatRow(
                        threadId = "55555555-5555-4555-8555-555555555555",
                        title = "Weekly roadmap notes",
                        state = WidgetChatState.Idle,
                        hasDraft = false,
                        sortAtMillis = nowMillis - 26 * 3_600_000L,
                    ),
                ),
        )

    private fun sampleQuietSnapshot(): StatusChatsWidgetSnapshot =
        StatusChatsWidgetSnapshot(
            userId = "user-capture",
            workspaceId = "org-capture",
            unreadCount = 0,
            workingCount = 0,
            updatedAtMillis = nowMillis,
            chats =
                listOf(
                    WidgetChatRow(
                        threadId = "44444444-4444-4444-8444-444444444444",
                        title = "Android widget specs & tokens",
                        state = WidgetChatState.Idle,
                        hasDraft = true,
                        sortAtMillis = nowMillis - 45 * 60_000L,
                    ),
                    WidgetChatRow(
                        threadId = "55555555-5555-4555-8555-555555555555",
                        title = "Weekly roadmap notes",
                        state = WidgetChatState.Idle,
                        hasDraft = false,
                        sortAtMillis = nowMillis - 26 * 3_600_000L,
                    ),
                ),
        )

    private fun createShowcaseRoot(activity: ComponentActivity, dark: Boolean): LinearLayout {
        val basePadH = dp(activity, 16)
        val basePadV = dp(activity, 8)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            setBackgroundColor(if (dark) 0xFF181512.toInt() else 0xFFEFE9E2.toInt())
            setPadding(basePadH, basePadV + dp(activity, 28), basePadH, basePadV + dp(activity, 36))
            layoutParams =
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                view.setPadding(
                    basePadH + bars.left,
                    basePadV + bars.top,
                    basePadH + bars.right,
                    basePadV + bars.bottom,
                )
                insets
            }
        }
    }

    private fun sectionHeader(context: Context, text: String, color: Int): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams =
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { bottomMargin = dp(context, 4) }
        }

    private fun captionLabel(context: Context, text: String, color: Int): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams =
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    .apply {
                        topMargin = dp(context, 6)
                        bottomMargin = dp(context, 4)
                    }
        }

    private fun widgetSlot(context: Context, widthDp: Int, heightDp: Int): AppWidgetHostView =
        AppWidgetHostView(context).apply {
            setAppWidget(nextWidgetId++, null)
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(context, widthDp), dp(context, heightDp))
        }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                context.resources.displayMetrics,
            )
            .roundToInt()
}
