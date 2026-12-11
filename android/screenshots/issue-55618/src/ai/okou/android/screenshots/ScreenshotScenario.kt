package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ChatArtifactResources
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.projectHistory
import ai.okou.android.historyEventWire
import ai.okou.android.resolvePalette
import android.content.res.Configuration
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)

    @Test
    fun captureResourcesAndDisabledNewChatInBothThemes() {
        val previousMode = device.executeShellCommand("cmd uimode night").trim()
        val mode = previousMode.substringAfter("Night mode: ")
        check(mode in setOf("yes", "no", "auto", "custom_schedule", "custom_bedtime"))
        try {
            for (dark in listOf(false, true)) {
                device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
                instrumentation.waitForIdleSync()
                val theme = if (dark) "dark" else "light"
                captureResources("resources-$theme.png", dark)
                captureDisabledNewChat("new-chat-disabled-$theme.png", dark)
            }
        } finally {
            device.executeShellCommand("cmd uimode night $mode")
        }
    }

    private fun captureResources(name: String, dark: Boolean) {
        ChatListApiFixture().use { api ->
            val artifacts = ArtifactApiFixture(api)
            artifacts.removedCatalogIds = setOf(artifacts.site.id, artifacts.slides.id)
            artifacts.install()
            val launch =
                HistoryEvent.decode(
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"source","kind":"mcp","clientName":"Release assistant"}]}}""",
                    ),
                )
            val transcript =
                projectHistory(
                    HistoryCheckpoint(
                        CHAT_PERSONAL,
                        listOf(launch),
                        HistoryCursor(launch.id, launch.seqId),
                    ),
                )
            capture(
                name,
                dark,
                ready = {
                    navigation.await(text(context.getString(R.string.chat_resources)))
                    val firstHeading =
                        navigation.await(text(context.getString(R.string.artifact_title)))
                    navigation.await(text(artifacts.checklist.title))
                    val lastArtifact = navigation.await(text(artifacts.summary.title))
                    val origin =
                        navigation.await(text(context.getString(R.string.chat_resources_origin)))
                    navigation.await(text("Release assistant"))
                    check(firstHeading.visibleBounds.top < lastArtifact.visibleBounds.top)
                    check(lastArtifact.visibleBounds.bottom < origin.visibleBounds.top)
                },
            ) { activity ->
                val model =
                    remember(activity) {
                        ViewModelProvider(
                            activity,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                    }
                ChatArtifactResources(
                    model = model,
                    threadId = CHAT_PERSONAL,
                    wide = false,
                    onClose = {},
                    history =
                        ConversationUiState(transcript = transcript, phase = HistoryPhase.Ready),
                    resourceFocusKey = null,
                    availableRelatedChats = emptyMap(),
                    threads = emptyList(),
                    onSource = {},
                    onResourceFocusTaken = {},
                    onOpenLink = { _, _ -> },
                    onOpenWorkflow = null,
                )
            }
        }
    }

    private fun captureDisabledNewChat(name: String, dark: Boolean) {
        val titles =
            listOf("Review release copy and assets", "Weekly team priorities", "Customer feedback")
        val chats = titles.mapIndexed { index, title ->
            ConfirmedChat(
                id = "10000000-1000-4000-8000-00000000000${index + 1}",
                title = title,
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        }
        val state =
            ChatListUiState(
                threads = chats,
                source = ChatListSource.Cache,
                confirmedAt = System.currentTimeMillis(),
            )
        capture(
            name,
            dark,
            ready = {
                navigation.await(text(titles.first()))
                verifyDisabledNewChatVisible(dark)
            },
        ) {
            Column {
                WorkspaceDetailTopBar(title = "Inbox")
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
                    newChat = { error("Disabled New chat fired") },
                    showInbox = {},
                    selectedChatId = null,
                    wide = false,
                    newChatEnabled = false,
                    chatActionsEnabled = false,
                    cachedRowsOpen = true,
                    startupSyncPending = false,
                    startupPending = false,
                    startupRecovery = null,
                    feedback = {},
                )
            }
        }
    }

    private fun verifyDisabledNewChatVisible(dark: Boolean) {
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
        val expected =
            colors.onSurface.copy(alpha = 0.12f).compositeOver(colors.background).toArgb()
        val screenshot = takeScreenshot()
        try {
            val x = screenshot.width - (48 * context.resources.displayMetrics.density).roundToInt()
            check(
                (screenshot.height * 3 / 4 until screenshot.height).any { y ->
                    val sample = screenshot.getPixel(x, y)
                    abs(Color.red(sample) - Color.red(expected)) <= 2 &&
                        abs(Color.green(sample) - Color.green(expected)) <= 2 &&
                        abs(Color.blue(sample) - Color.blue(expected)) <= 2
                },
            ) {
                "The disabled New chat container is missing from the bottom edge"
            }
        } finally {
            screenshot.recycle()
        }
    }

    private fun capture(
        name: String,
        dark: Boolean,
        ready: () -> Unit,
        content: @Composable (ComponentActivity) -> Unit,
    ) {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val bars =
                    if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
                    else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                activity.setContent {
                    OkouTheme(dark = dark) {
                        Surface(
                            Modifier.fillMaxSize(),
                            color = MaterialTheme.colorScheme.background,
                        ) {
                            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                                content(activity)
                            }
                        }
                    }
                }
            }
            try {
                ready()
                val nightMask =
                    context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                check(
                    nightMask ==
                        if (dark) Configuration.UI_MODE_NIGHT_YES
                        else Configuration.UI_MODE_NIGHT_NO,
                )
                ScreenshotCapture.capture(name)
            } catch (failure: Throwable) {
                runCatching { ScreenshotCapture.capture("failure-$name") }
                    .exceptionOrNull()
                    ?.let(failure::addSuppressed)
                throw failure
            }
        }
    }

    private fun text(label: String) = By.pkg(context.packageName).textContains(label)
}
