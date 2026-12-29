package ai.okou.android

import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.*
import kotlinx.coroutines.*

internal abstract class OkouLiveTransitionFixture : ActivityFileFixture() {
    protected val input = DirectNavigationEventInput()
    protected val owners = mutableMapOf<Boolean, LifecycleOwner>()
    protected val testIdentity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    protected var showingDetail by mutableStateOf(true)

    protected fun attachBackInput(): Unit = compose.runOnUiThread {
        compose.activity.navigationEventDispatcher.addInput(input)
    }

    protected fun drag(progress: Float = 0.72f) = updateAndSettle {
        input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
        val event = NavigationEvent(progress = progress, swipeEdge = NavigationEvent.EDGE_LEFT)
        input.backProgressed(event)
    }

    protected fun commitBack() = updateAndSettle { input.backCompleted() }

    protected fun renderStaticLayer(
        label: String,
        interactive: () -> Boolean,
        useOkouTheme: Boolean = false,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        val layer: @Composable () -> Unit = {
            LiveTransitionContent(
                updateTransition(true, label = label),
                enterMillis = 0,
                enterDelayMillis = 0,
                exitMillis = 0,
                modifier = Modifier.size(360.dp, 640.dp),
                liveState = interactive(),
                enabled = false,
            ) {
                content()
            }
        }
        if (useOkouTheme) OkouTheme(false, content = layer) else MaterialTheme(content = layer)
    }

    protected fun renderNav(
        vararg locals: ProvidedValue<*>,
        trackOwners: Boolean = false,
        detailModifier: Modifier = Modifier,
        home: @Composable () -> Unit,
    ) {
        attachBackInput()
        compose.setContent {
            val display: @Composable () -> Unit = {
                OkouNavDisplay(
                    backStack = if (showingDetail) listOf(false, true) else listOf(false),
                    modifier = Modifier.size(360.dp, 640.dp).testTag("viewport"),
                    onBack = if (showingDetail) ({ showingDetail = false }) else null,
                    transition = { _, to, _ ->
                        if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop
                    },
                ) { detail ->
                    if (trackOwners) {
                        val owner = LocalLifecycleOwner.current
                        DisposableEffect(owner) {
                            owners[detail] = owner
                            onDispose { owners.remove(detail) }
                        }
                    }
                    if (detail)
                        Box(detailModifier.fillMaxSize().background(Color.Blue).testTag("detail"))
                    else home()
                }
            }
            val provided: @Composable () -> Unit =
                if (locals.isEmpty()) display
                else ({ CompositionLocalProvider(*locals, content = display) })
            MaterialTheme(content = provided)
        }
    }

    protected fun confirmedChat(id: String, title: String, date: String) =
        testConfirmedChat(id, title, sortAt = date, muted = null)

    protected fun withViewModels(block: (ViewModelStore) -> Unit) =
        compose.withViewModelStore(block)

    protected fun historyService(
        events: (threadId: String) -> List<HistoryEvent>,
        onMarkRead: () -> Unit = {},
        onFollowup: (() -> ConversationFollowup)? = null,
    ): ConversationHistoryService =
        directHistoryService(
            onFollowup,
            onMarkRead = { _, _ ->
                onMarkRead()
                ReadState(CHAT_DATE)
            },
        ) { threadId, cursor ->
            val decoded = events(threadId)
            val last = decoded.last()
            if (cursor.seqId >= last.seqId) HistoryPage(emptyList(), cursor, false)
            else HistoryPage(decoded, HistoryCursor(last.id, last.seqId), false)
        }

    protected fun awaitJobs(jobs: List<Job>) = waitMainIdle(5_000) { jobs.all(Job::isCompleted) }
}
