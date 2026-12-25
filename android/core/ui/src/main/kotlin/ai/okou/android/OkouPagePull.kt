package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.state.rememberSavedBoolean
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * A page being pulled down to dismiss it, drawn by whatever presented the page: only the presenter
 * can show what is under it. The page's own gesture finds that presenter with [presenter].
 */
@Stable
abstract class OkouPagePull(private val outer: OkouPagePull? = null) {
    /** Whether this presenter would dismiss the page downward right now. */
    protected abstract val canPull: Boolean

    /**
     * The nearest presenter that would dismiss the page. A level inside a preview (an archive's
     * entry) goes back sideways, so a pull there takes the whole preview down, as on iOS.
     */
    fun presenter(): OkouPagePull? = if (canPull) this else outer?.presenter()

    /**
     * The finger holds the page at [progress] of its own height. The first call starts the pull.
     */
    abstract fun pull(progress: Float)

    /** The finger left: carry the page out, or let it settle back. */
    abstract fun release(dismiss: Boolean)
}

val LocalOkouPagePull = compositionLocalOf<OkouPagePull?> { null }

/** The pull of an [OkouNavDisplay], which seeks its pop to [progress]. */
internal class NavPagePull(outer: OkouPagePull?) : OkouPagePull(outer) {
    override var canPull by mutableStateOf(false)
        private set

    var progress by mutableStateOf<Float?>(null)
        private set

    var onRelease: (Boolean) -> Unit = {}

    fun allow(allowed: Boolean) {
        canPull = allowed
        // The page went another way under the finger.
        if (!allowed) progress = null
    }

    override fun pull(progress: Float) {
        if (canPull) this.progress = progress.coerceIn(0f, 1f)
    }

    override fun release(dismiss: Boolean) {
        if (progress == null) return
        progress = null
        onRelease(dismiss)
    }
}

/**
 * A preview in a window of its own ([SettingsModal] with its page's ground), which moves as
 * [WorkspacePageMotion.Preview] moves one in the page stack: it rises, follows a pull and leaves
 * downward. [content] receives the dismissal that plays that exit before [onDismissed].
 */
@Composable
fun OkouPreviewWindowPage(
    onDismissed: () -> Unit,
    content: @Composable (dismiss: () -> Unit) -> Unit,
) {
    // A recreated window is already open; only the first one rises.
    var opened by rememberSavedBoolean()
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val latestDismissed by rememberUpdatedState(onDismissed)
    val pull = remember {
        WindowPagePull(scope, opened || reducedMotion, reducedMotion) { latestDismissed() }
    }
    SideEffect { pull.reducedMotion = reducedMotion }
    LaunchedEffect(pull) {
        pull.settle()
        opened = true
    }
    CompositionLocalProvider(LocalOkouPagePull provides pull) {
        Box(
            Modifier.fillMaxSize()
                .drawBehind {
                    drawRect(Color.Black.copy(alpha = SlideOverScrimMaxAlpha * (1f - pull.away)))
                }
                .graphicsLayer { translationY = pull.away * size.height },
        ) {
            content(pull::dismiss)
        }
    }
}

@Stable
private class WindowPagePull(
    private val scope: CoroutineScope,
    opened: Boolean,
    var reducedMotion: Boolean,
    private val onDismissed: () -> Unit,
) : OkouPagePull() {
    private val position = Animatable(if (opened) 0f else 1f)
    private var leaving by mutableStateOf(false)

    /** How far the page is from its place, in its own heights. */
    val away: Float
        get() = position.value

    override val canPull: Boolean
        get() = !leaving

    override fun pull(progress: Float) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            position.snapTo(progress.coerceIn(0f, 1f))
        }
    }

    override fun release(dismiss: Boolean) {
        if (dismiss) dismiss() else scope.launch { settle() }
    }

    suspend fun settle() = slideTo(0f)

    fun dismiss() {
        if (leaving) return
        leaving = true
        scope.launch {
            slideTo(1f)
            onDismissed()
        }
    }

    private suspend fun slideTo(place: Float) {
        if (reducedMotion) {
            position.snapTo(place)
            return
        }
        val left = (OkouMotion.pageMillis * abs(place - position.value)).roundToInt()
        position.animateTo(place, tween(left, easing = OkouMotion.pageEasing))
    }
}
