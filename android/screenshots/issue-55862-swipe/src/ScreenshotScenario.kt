package ai.okou.android.screenshots

import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenshotCapture
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.resolvePalette
import android.content.res.Configuration
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val time = "2026-12-01T00:00:00.000Z"

    private fun chat(id: String, title: String) =
        ConfirmedChat(
            id = id,
            projectId = null,
            title = title,
            createdAt = time,
            updatedAt = time,
            sortAt = time,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
            pinOrder = null,
        )

    private val state =
        ChatListUiState(
            threads =
                listOf(
                    chat("1", "Weekly plan"),
                    chat("2", "Design review"),
                    chat("3", "Travel notes"),
                ),
            listPhase = ChatReadPhase.Ready,
            confirmedAt = 100L,
            source = ChatListSource.Network,
            indicators = Indicators(emptyMap(), emptyMap()),
            draftThreadIds = setOf("1", "3"),
            projectList =
                ProjectListUiState(
                    rows = listOf(ConfirmedProject("4", "Research", time, time)),
                    phase = ChatReadPhase.Ready,
                    source = ChatListSource.Network,
                    hasArchiveMetadata = true,
                ),
        )

    @Test
    fun listSwipes() {
        capture("read", 60, "en")
        capture("archive", -158, "en")
        capture("project", 165, "fr", project = true)
        capture("long", -124, "de", narrow = true)
        capture("rtl", 73, "de", narrow = true, rtl = true)
    }

    private fun capture(
        name: String,
        distance: Int,
        language: String,
        project: Boolean = false,
        narrow: Boolean = false,
        rtl: Boolean = false,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val density = instrumentation.targetContext.resources.displayMetrics.density
        val dark = rtl
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val config =
                    Configuration(activity.resources.configuration).apply {
                        setLocale(Locale.forLanguageTag(language))
                        if (narrow) {
                            fontScale = 2f
                            screenWidthDp = 320
                        }
                    }
                val context = activity.createConfigurationContext(config)
                activity.setContent {
                    CompositionLocalProvider(
                        LocalContext provides context,
                        LocalConfiguration provides config,
                        LocalLayoutDirection provides
                            if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                        LocalDensity provides Density(density, config.fontScale),
                    ) {
                        OkouTheme(dark = dark) {
                            Box(
                                Modifier.fillMaxSize()
                                    .background(MaterialTheme.colorScheme.surface)
                                    .systemBarsPadding(),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                Box(
                                    Modifier.width(if (narrow) 320.dp else 410.dp).fillMaxHeight(),
                                ) {
                                    ChatListScreen(
                                        state = state,
                                        composer = null,
                                        open = {},
                                        provisionalChats = emptyList(),
                                        openProvisional = {},
                                        performRowAction = { _, _ -> false },
                                        requestMove = {},
                                        moveFocus = null,
                                        onMoveFocusFinished = {},
                                        renameThread = { _, _ -> },
                                        renameProject = { _, _ -> },
                                        setProjectArchived = { _, _ -> false },
                                        stepProject = { _, _ -> false },
                                        renameFocus = null,
                                        onRenameFocusFinished = {},
                                        requestDeleteProject = {},
                                        confirmingProjectDelete = null,
                                        projectExpansion = null,
                                        listState = rememberLazyListState(),
                                        undoReturnFocus = remember { DirectoryReturnFocus() },
                                        newChat = {},
                                        showInbox = {},
                                        selectedChatId = null,
                                        wide = false,
                                        newChatEnabled = true,
                                        chatActionsEnabled = true,
                                        cachedRowsOpen = false,
                                        startupSyncPending = false,
                                        startupPending = false,
                                        startupRecovery = null,
                                        feedback = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }
            val target = if (project) "Research" else "Design review"
            val bounds =
                checkNotNull(device.wait(Until.findObject(By.text(target)), 10000)) { target }
                    .visibleBounds
            val rowY = bounds.centerY()
            val centerX = device.displayWidth / 2
            val finger =
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            val downTime = SystemClock.uptimeMillis()
            fun touch(activity: ComponentActivity, action: Int, dx: Int) {
                val point =
                    MotionEvent.PointerCoords().apply {
                        x = centerX + dx * density
                        y = rowY.toFloat()
                        pressure = 1f
                        size = 1f
                    }
                val event =
                    MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        action,
                        1,
                        arrayOf(finger),
                        arrayOf(point),
                        0,
                        0,
                        1f,
                        1f,
                        0,
                        0,
                        InputDevice.SOURCE_TOUCHSCREEN,
                        0,
                    )
                try {
                    check(activity.dispatchTouchEvent(event) || action == MotionEvent.ACTION_CANCEL)
                } finally {
                    event.recycle()
                }
            }
            val scheme = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
            val expected =
                (if (kotlin.math.abs(distance) >= 72) scheme.primary else scheme.secondaryContainer)
                    .toArgb()
            try {
                scenario.onActivity {
                    touch(it, MotionEvent.ACTION_DOWN, 0)
                    touch(it, MotionEvent.ACTION_MOVE, distance / 2)
                    touch(it, MotionEvent.ACTION_MOVE, distance)
                }
                val half = if (distance > 0) 0 until centerX else centerX until device.displayWidth
                val end = SystemClock.uptimeMillis() + 5000
                while (true) {
                    val image = takeScreenshot()
                    val count =
                        try {
                            half.count { image.getPixel(it, rowY) == expected }
                        } finally {
                            image.recycle()
                        }
                    if (count > 16 * density) break
                    check(SystemClock.uptimeMillis() < end) { "No $name reveal at $bounds" }
                }
                ScreenshotCapture.capture("$name.png")
            } catch (error: Throwable) {
                ScreenshotCapture.capture("failed-$name.png")
                throw error
            } finally {
                scenario.onActivity { touch(it, MotionEvent.ACTION_CANCEL, distance) }
            }
        }
    }
}
