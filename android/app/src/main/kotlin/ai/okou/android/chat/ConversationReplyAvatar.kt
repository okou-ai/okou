package ai.okou.android.chat

import ai.okou.android.R
import android.content.Context
import android.graphics.drawable.AnimatedVectorDrawable
import android.view.View
import android.widget.ImageView
import androidx.appcompat.content.res.AppCompatResources
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest

internal val ReplyAvatarSize = 32.dp
internal val ReplyAvatarCornerRadius = 10.dp

// The activity and its first reply occupy different lazy items. The conversation owns
// playback so replacing the visible host does not restart the eight-second animation.
internal class ReplyAvatarPlayback(context: Context) {
    val viewport = LayoutBoundsHolder()
    val drawable by
        lazy(LazyThreadSafetyMode.NONE) {
            AppCompatResources.getDrawable(context, R.drawable.avd_okou_idle_avatar)
                as AnimatedVectorDrawable
        }
    private var visibleHost by mutableStateOf<Any?>(null)

    fun visibility(host: Any, visible: Boolean) {
        if (visible) visibleHost = host else if (visibleHost === host) visibleHost = null
    }

    suspend fun playWhileVisible() {
        var playing = false
        try {
            snapshotFlow { visibleHost != null }
                .collectLatest { visible ->
                    if (visible && !playing) {
                        drawable.start()
                        playing = true
                    } else if (!visible && playing) {
                        // Allow the replacement host to report its bounds in the same layout pass.
                        withFrameNanos {}
                        if (visibleHost == null) {
                            drawable.stop()
                            playing = false
                        }
                    }
                }
        } finally {
            if (playing) drawable.stop()
        }
    }
}

@Composable
internal fun rememberReplyAvatarPlayback(): ReplyAvatarPlayback {
    val context = LocalContext.current
    val playback = remember(context) { ReplyAvatarPlayback(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(playback, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { playback.playWhileVisible() }
    }
    return playback
}

@Composable
internal fun ConversationReplyAvatar(phase: ReplyPhase?, playback: ReplyAvatarPlayback?) {
    val host = remember { Any() }
    if (playback != null) {
        DisposableEffect(playback) { onDispose { playback.visibility(host, false) } }
    }

    Box(
        Modifier.size(ReplyAvatarSize)
            .clip(RoundedCornerShape(ReplyAvatarCornerRadius))
            .testTag("conversation_reply_avatar")
            .then(
                if (playback == null) Modifier
                else
                    Modifier.onVisibilityChanged(
                        minFractionVisible = 0f,
                        viewportBounds = playback.viewport,
                    ) {
                        playback.visibility(host, it)
                    },
            ),
    ) {
        Image(
            painterResource(R.drawable.okou_avatar_texture),
            null,
            Modifier.matchParentSize(),
            contentScale = ContentScale.FillBounds,
        )
        if (playback != null) {
            AndroidView(
                factory = { context ->
                    ImageView(context).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        scaleType = ImageView.ScaleType.FIT_XY
                    }
                },
                modifier = Modifier.matchParentSize(),
                update = { it.setImageDrawable(playback.drawable) },
            )
        } else {
            val frame =
                when (phase) {
                    ReplyPhase.Failed -> R.drawable.ic_okou_reply_failed
                    ReplyPhase.Stopped -> R.drawable.ic_okou_reply_stopped
                    else -> R.drawable.ic_okou_idle_avatar
                }
            Image(
                painterResource(frame),
                null,
                Modifier.matchParentSize(),
            )
        }
    }
}
