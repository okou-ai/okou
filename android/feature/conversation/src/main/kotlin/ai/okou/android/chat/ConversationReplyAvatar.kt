package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.feature.conversation.R
import ai.okou.android.rememberReducedMotion
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest

val ReplyAvatarSize = OkouAvatarSize.message

// Same-sized reply rows can reuse the texture and the idle vector's raster for this list.
internal class ReplyAvatarPainters(val texture: Painter, val idle: Painter)

internal val LocalReplyAvatarPainters = compositionLocalOf<ReplyAvatarPainters?> { null }

@Composable
internal fun rememberReplyAvatarPainters(): ReplyAvatarPainters {
    android.os.Trace.beginSection("entry:avatar")
    val texture = painterResource(R.drawable.okou_avatar_texture)
    val idle =
        if (entryDisplayVariant == 2) painterResource(R.drawable.okou_ic_idle_avatar)
        else rememberVectorPainter(ImageVector.vectorResource(R.drawable.okou_ic_idle_avatar))
    android.os.Trace.endSection()
    android.os.Trace.beginSection("entry:idle:${System.identityHashCode(idle)}")
    android.os.Trace.endSection()
    return remember(texture, idle) {
        android.os.Trace.beginSection("entry:binding")
        android.os.Trace.endSection()
        ReplyAvatarPainters(texture, idle)
    }
}

internal const val AvatarIdleCycleNanos = 8_000_000_000L

// The activity and its first reply occupy different lazy items. The conversation owns
// playback so replacing the visible host does not restart the eight-second animation.
class ReplyAvatarPlayback(
    private val isScrolling: () -> Boolean = { false },
    private val isReducedMotion: () -> Boolean = { false },
    private val isInteractive: () -> Boolean = { true },
) {
    private val visibleHosts = HashSet<Any>(2)
    private var hasVisibleHost by mutableStateOf(false)
    private var elapsedNanosState by mutableLongStateOf(0L)

    // Read strictly inside the Canvas draw phase so frame ticks trigger zero recompositions.
    val elapsedNanos: Long
        get() = elapsedNanosState

    val progress: Float
        get() = elapsedNanosState.toFloat() / AvatarIdleCycleNanos

    fun visibility(host: Any, visible: Boolean) {
        val changed = if (visible) visibleHosts.add(host) else visibleHosts.remove(host)
        if (changed) hasVisibleHost = visibleHosts.isNotEmpty()
    }

    suspend fun playWhileVisible() {
        snapshotFlow {
            when {
                isReducedMotion() -> PlaybackMode.ReducedMotion
                hasVisibleHost && isInteractive() && !isScrolling() -> PlaybackMode.Playing
                else -> PlaybackMode.Paused
            }
        }
            .collectLatest { mode ->
                when (mode) {
                    PlaybackMode.ReducedMotion -> elapsedNanosState = 0L
                    PlaybackMode.Paused -> Unit
                    PlaybackMode.Playing -> {
                        var lastFrameNanos = Long.MIN_VALUE
                        while (true) {
                            withInfiniteAnimationFrameNanos { frameNanos ->
                                if (lastFrameNanos != Long.MIN_VALUE) {
                                    val delta = (frameNanos - lastFrameNanos).coerceAtLeast(0L)
                                    elapsedNanosState =
                                        (elapsedNanosState + delta) % AvatarIdleCycleNanos
                                }
                                lastFrameNanos = frameNanos
                            }
                        }
                    }
                }
            }
    }

    private enum class PlaybackMode {
        Playing,
        Paused,
        ReducedMotion,
    }
}

@Composable
fun rememberReplyAvatarPlayback(
    scrollState: ScrollableState? = null,
): ReplyAvatarPlayback {
    val reducedMotion = rememberUpdatedState(rememberReducedMotion())
    val interactive = rememberUpdatedState(LocalDestinationInteractive.current)
    val playback =
        remember(scrollState) {
            ReplyAvatarPlayback(
                isScrolling = { scrollState?.isScrollInProgress == true },
                isReducedMotion = { reducedMotion.value },
                isInteractive = { interactive.value },
            )
        }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(playback, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { playback.playWhileVisible() }
    }
    return playback
}

@Composable
internal fun ConversationReplyAvatar(
    phase: ReplyPhase?,
    playback: ReplyAvatarPlayback?,
    contentDescription: String? = null,
) {
    val terminal = phase == ReplyPhase.Failed || phase == ReplyPhase.Stopped
    OkouAvatar(
        ReplyAvatarSize,
        Modifier.testTag("conversation_reply_avatar"),
        still =
            when (phase) {
                ReplyPhase.Failed -> R.drawable.okou_ic_reply_failed
                ReplyPhase.Stopped -> R.drawable.okou_ic_reply_stopped
                else -> R.drawable.okou_ic_idle_avatar
            },
        playback = if (terminal) null else playback,
        contentDescription = contentDescription,
    )
}

/**
 * iOS `OkouAvatar`: Okou over the brand tile, in a square with corners at 30 % of its size. The
 * artwork overhangs the square, so the collar is cut at the bottom edge and the bun stays inside
 * the top one. It holds [still] unless a [playback] runs, which pauses while off screen, scrolling,
 * back-stacked, or stopped. Leave [contentDescription] out where the text beside it already names
 * Okou.
 */
@Composable
fun OkouAvatar(
    size: Dp,
    modifier: Modifier = Modifier,
    @DrawableRes still: Int = R.drawable.okou_ic_idle_avatar,
    playback: ReplyAvatarPlayback? = null,
    contentDescription: String? = null,
) {
    android.os.Trace.beginSection("entry:avatar")
    if (entryDisplayVariant == 0) {
        val host = remember { AvatarHost() }
        if (playback != null) {
            DisposableEffect(playback) {
                if (host.visible) playback.visibility(host, true)
                onDispose { playback.visibility(host, false) }
            }
        } else {
            SideEffect { host.visible = false }
        }

        Box(
            modifier
                .size(size)
                .then(
                    if (playback == null) Modifier
                    else
                        Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible ->
                            host.visible = visible
                            playback.visibility(host, visible)
                        },
                )
                .clip(RoundedCornerShape(size * AvatarCornerRatio))
                .drawWithContent {
                    android.os.Trace.beginSection("entry:paint-avatar")
                    drawContent()
                    android.os.Trace.endSection()
                }
                .then(
                    if (contentDescription == null) Modifier
                    else Modifier.semantics { this.contentDescription = contentDescription },
                ),
        ) {
            Image(
                painterResource(R.drawable.okou_avatar_texture),
                null,
                Modifier.matchParentSize(),
                contentScale = ContentScale.FillBounds,
            )
            if (playback != null) {
                val pose = remember { AvatarIdlePose() }
                Canvas(Modifier.matchParentSize()) {
                    val width = this.size.width * AvatarArtworkScale
                    val height = this.size.height * AvatarArtworkScale
                    translate(
                        left = this.size.width * AvatarArtworkLeft,
                        top = this.size.height * AvatarArtworkTop,
                    ) {
                        drawOkouIdleAvatar(playback.progress, pose, Size(width, height))
                    }
                }
            } else {
                val artwork =
                    Modifier.wrapContentSize(Alignment.TopStart, unbounded = true)
                        .offset(size * AvatarArtworkLeft, size * AvatarArtworkTop)
                        .size(size * AvatarArtworkScale)
                Image(painterResource(still), null, artwork)
            }
        }
        android.os.Trace.endSection()
        return
    }
    val visibility =
        if (playback == null) Modifier
        else {
            val host = remember { AvatarHost() }
            DisposableEffect(playback) {
                if (host.visible) playback.visibility(host, true)
                onDispose { playback.visibility(host, false) }
            }
            Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible ->
                host.visible = visible
                playback.visibility(host, visible)
            }
        }
    val shared = LocalReplyAvatarPainters.current
    val texture = shared?.texture ?: painterResource(R.drawable.okou_avatar_texture)
    val tile =
        modifier
            .size(size)
            .then(visibility)
            .clip(RoundedCornerShape(size * AvatarCornerRatio))
            .drawWithContent {
                android.os.Trace.beginSection("entry:paint-avatar")
                drawContent()
                android.os.Trace.endSection()
            }
            .paint(texture, sizeToIntrinsics = false, contentScale = ContentScale.FillBounds)
            .then(
                if (contentDescription == null) Modifier
                else Modifier.semantics { this.contentDescription = contentDescription },
            )
    if (playback != null) {
        val pose = remember { AvatarIdlePose() }
        Canvas(tile) {
            val artwork = this.size * AvatarArtworkScale
            translate(
                left = this.size.width * AvatarArtworkLeft,
                top = this.size.height * AvatarArtworkTop,
            ) {
                drawOkouIdleAvatar(playback.progress, pose, artwork)
            }
        }
    } else {
        val expression =
            if (shared != null && still == R.drawable.okou_ic_idle_avatar) shared.idle
            else painterResource(still)
        val artwork =
            tile
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .offset(size * AvatarArtworkLeft, size * AvatarArtworkTop)
                .size(size * AvatarArtworkScale)
        Image(expression, null, artwork)
    }
    android.os.Trace.endSection()
}

private class AvatarHost(var visible: Boolean = false)

data class AvatarIdlePose(
    var breathingScaleX: Float = 1f,
    var breathingScaleY: Float = 1f,
    var headFloatY: Float = 0f,
    var headTurnDeg: Float = 0f,
    var backHairDeg: Float = 0f,
    var bunBounceDeg: Float = 0f,
    var bunScaleX: Float = 1f,
    var bunScaleY: Float = 1f,
    var faceIdleX: Float = 0f,
    var faceIdleY: Float = 0f,
    var eyeBlinkScaleY: Float = 1f,
    var smileDeg: Float = 0f,
    var fringeDeg: Float = 0f,
)

fun evaluateOkouIdlePose(
    progress: Float,
    out: AvatarIdlePose = AvatarIdlePose(),
): AvatarIdlePose = out.apply {
    breathingScaleX = BreathingScaleXTrack.evaluate(progress)
    breathingScaleY = BreathingScaleYTrack.evaluate(progress)
    headFloatY = HeadFloatYTrack.evaluate(progress)
    headTurnDeg = HeadTurnTrack.evaluate(progress)
    backHairDeg = BackHairRotationTrack.evaluate(progress)
    bunBounceDeg = BunBounceRotationTrack.evaluate(progress)
    bunScaleX = BunStretchScaleXTrack.evaluate(progress)
    bunScaleY = BunStretchScaleYTrack.evaluate(progress)
    faceIdleX = FaceIdleXTrack.evaluate(progress)
    faceIdleY = FaceIdleYTrack.evaluate(progress)
    eyeBlinkScaleY = EyeBlinkScaleYTrack.evaluate(progress)
    smileDeg = SmileRotationTrack.evaluate(progress)
    fringeDeg = FringeRotationTrack.evaluate(progress)
}

internal fun DrawScope.drawOkouIdleAvatar(
    progress: Float,
    pose: AvatarIdlePose = AvatarIdlePose(),
    artworkSize: Size = size,
) {
    val artwork = OkouIdleAvatarArtwork
    val scaleX = artworkSize.width / AvatarViewportSize
    val scaleY = artworkSize.height / AvatarViewportSize
    evaluateOkouIdlePose(progress, pose)

    withTransform({
        scale(scaleX, scaleY, pivot = Offset.Zero)
        translate(top = AvatarArtTranslateY)
        clipRect(0f, 0f, AvatarViewportSize, AvatarClipHeight)
    }) {
        drawFilledStroked(artwork.neck, AvatarSkinColor)
        withTransform({ scale(pose.breathingScaleX, pose.breathingScaleY, pivot = TorsoPivot) }) {
            drawFilledStroked(artwork.torsoBody, AvatarTorsoColor)
            drawPath(artwork.torsoRibs, AvatarInkColor, style = AvatarStroke)
        }
        withTransform({
            translate(top = pose.headFloatY)
            rotate(pose.headTurnDeg, pivot = HeadTurnPivot)
        }) {
            withTransform({ rotate(pose.backHairDeg, pivot = BackHairPivot) }) {
                drawFilledStroked(artwork.backHair, AvatarHairColor)
                withTransform({
                    rotate(pose.bunBounceDeg, pivot = BunPivot)
                    scale(pose.bunScaleX, pose.bunScaleY, pivot = BunPivot)
                }) {
                    drawFilledStroked(artwork.bun, AvatarHairColor)
                }
            }
            drawFilledStroked(artwork.head, AvatarSkinColor)
            drawPath(artwork.earRight, AvatarInkColor, style = AvatarStroke)
            drawPath(artwork.earLeft, AvatarInkColor, style = AvatarStroke)
            withTransform({ translate(left = pose.faceIdleX, top = pose.faceIdleY) }) {
                drawFilledStroked(artwork.nose, AvatarNoseColor)
                withTransform({ scale(1f, pose.eyeBlinkScaleY, pivot = EyeLeftPivot) }) {
                    drawPath(artwork.eyeLeft, AvatarInkColor)
                }
                withTransform({ scale(1f, pose.eyeBlinkScaleY, pivot = EyeRightPivot) }) {
                    drawPath(artwork.eyeRight, AvatarInkColor)
                }
                withTransform({ rotate(pose.smileDeg, pivot = SmilePivot) }) {
                    drawPath(artwork.smile, AvatarInkColor, style = AvatarStroke)
                }
            }
            withTransform({ rotate(pose.fringeDeg, pivot = FringePivot) }) {
                drawFilledStroked(artwork.fringeRight, AvatarHairColor)
                drawFilledStroked(artwork.fringeLeft, AvatarHairColor)
            }
        }
    }
}

private fun DrawScope.drawFilledStroked(path: Path, fill: Color) {
    drawPath(path, fill)
    drawPath(path, AvatarInkColor, style = AvatarStroke)
}

private class AvatarKeyframeTrack(
    private val fractions: FloatArray,
    private val values: FloatArray,
) {
    init {
        require(fractions.size >= 2 && fractions.size == values.size)
    }

    fun evaluate(progress: Float): Float {
        val clamped = progress.coerceIn(0f, 1f)
        val last = fractions.lastIndex
        if (clamped <= fractions[0]) return values[0]
        if (clamped >= fractions[last]) return values[last]
        for (index in 1..last) {
            val endFraction = fractions[index]
            if (clamped <= endFraction) {
                val startFraction = fractions[index - 1]
                val span = endFraction - startFraction
                val local = if (span <= 0f) 1f else (clamped - startFraction) / span
                val eased = AvatarIdleEasing.transform(local)
                val startValue = values[index - 1]
                return startValue + (values[index] - startValue) * eased
            }
        }
        return values[last]
    }
}

private object OkouIdleAvatarArtwork {
    val neck: Path = parsePath("M292.579 432.408H225.375V486.581H292.579V432.408Z")
    val torsoBody: Path = parsePath("M322.917 461.163H195.065V511.995H322.917V461.163Z")
    val torsoRibs: Path =
        Path().apply {
            for (x in TorsoRibXs) {
                moveTo(x, 461.163f)
                lineTo(x, 511.995f)
            }
        }
    val backHair: Path =
        parsePath(
            "M169.134 198.769C169.134 149.726 209.361 109.965 258.978 109.965" +
                "C308.596 109.965 348.823 149.726 348.823 198.769",
        )
    val bun: Path =
        parsePath(
            "M258.989 109.967C280.13 109.967 297.269 93.0268 297.269 72.13" +
                "C297.269 51.2332 280.13 34.293 258.989 34.293" +
                "C237.847 34.293 220.708 51.2332 220.708 72.13" +
                "C220.708 93.0268 237.847 109.967 258.989 109.967Z",
        )
    val head: Path =
        parsePath(
            "M411.697 267.59H392.232" +
                "C375.909 210.008 322.467 167.749 258.985 167.749" +
                "C195.503 167.749 142.06 210.008 125.737 267.59H106.273" +
                "C85.6128 267.59 68.8801 284.129 68.8801 304.55" +
                "C68.8801 324.936 85.6128 341.509 106.273 341.509H125.737" +
                "C142.06 399.092 195.503 441.35 258.985 441.35" +
                "C322.467 441.35 375.909 399.092 392.232 341.509H411.697" +
                "C432.357 341.509 449.089 324.97 449.089 304.55" +
                "C449.089 284.163 432.357 267.59 411.697 267.59Z",
        )
    val earRight: Path =
        parsePath(
            "M412.795 286.557C422.834 286.557 430.962 294.59 430.962 304.514" +
                "C430.962 314.437 422.834 322.47 412.795 322.47",
        )
    val earLeft: Path =
        parsePath(
            "M105.172 322.508C95.1326 322.508 87.0053 314.475 87.0053 304.552" +
                "C87.0053 294.628 95.1326 286.595 105.172 286.595",
        )
    val nose: Path =
        parsePath(
            "M275.858 307.249C275.858 298.003 268.282 290.508 258.937 290.508" +
                "C249.592 290.508 242.017 298.003 242.017 307.249V337.694" +
                "C242.017 346.941 249.592 354.436 258.937 354.436" +
                "C268.282 354.436 275.858 346.941 275.858 337.694V307.249Z",
        )
    val eyeLeft: Path =
        parsePath(
            "M194.833 304.55C201.339 304.55 206.614 299.336 206.614 292.905" +
                "C206.614 286.474 201.339 281.26 194.833 281.26" +
                "C188.326 281.26 183.051 286.474 183.051 292.905" +
                "C183.051 299.336 188.326 304.55 194.833 304.55Z",
        )
    val eyeRight: Path =
        parsePath(
            "M323.121 304.55C329.628 304.55 334.902 299.336 334.902 292.905" +
                "C334.902 286.474 329.628 281.26 323.121 281.26" +
                "C316.614 281.26 311.34 286.474 311.34 292.905" +
                "C311.34 299.336 316.614 304.55 323.121 304.55Z",
        )
    val smile: Path = parsePath("M269.553 378.47C285.432 376.276 299.638 364.767 304.931 349.78")
    val fringeRight: Path =
        parsePath(
            "M258.985 167.749C258.985 195.764 258.985 267.59 392.232 267.59" +
                "C392.232 267.59 369.694 173.453 258.985 167.749Z",
        )
    val fringeLeft: Path =
        parsePath(
            "M258.983 167.749C258.983 195.764 258.983 267.59 125.736 267.59" +
                "C125.736 267.59 148.274 173.453 258.983 167.749Z",
        )

    private fun parsePath(pathData: String): Path = PathParser().parsePathString(pathData).toPath()
}

// iOS draws a 40-unit square and the artwork 48 units wide, 4 to the left of it and 1.5 above.
private const val AvatarCornerRatio = 0.3f
private const val AvatarArtworkScale = 48f / 40f
private const val AvatarArtworkLeft = -4f / 40f
private const val AvatarArtworkTop = -1.5f / 40f
private const val AvatarViewportSize = 518f
private const val AvatarArtTranslateY = 3f
private const val AvatarClipHeight = 512f
private const val AvatarStrokeWidth = 7.72942f

private val AvatarInkColor = Color(0xFF252121)
private val AvatarSkinColor = Color(0xFFFFA500)
private val AvatarTorsoColor = Color(0xFF96D82D)
private val AvatarHairColor = Color(0xFF3363D3)
private val AvatarNoseColor = Color(0xFFFFC6E2)
private val AvatarStroke =
    Stroke(width = AvatarStrokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val AvatarIdleEasing = CubicBezierEasing(0.45f, 0f, 0.55f, 1f)

private val TorsoPivot = Offset(259f, 512f)
private val HeadTurnPivot = Offset(259f, 442f)
private val BackHairPivot = Offset(259f, 195f)
private val BunPivot = Offset(259f, 110f)
private val EyeLeftPivot = Offset(194.833f, 292.905f)
private val EyeRightPivot = Offset(323.121f, 292.905f)
private val SmilePivot = Offset(269.553f, 378.47f)
private val FringePivot = Offset(259f, 168f)

private val TorsoRibXs = floatArrayOf(214.928f, 233.22f, 251.472f, 269.719f, 287.928f, 306.224f)
private val QuarterFractions = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)

private val BreathingScaleXTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(1f, 1.008f, 1f, 1.008f, 1f))
private val BreathingScaleYTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(1f, 1.045f, 1f, 1.045f, 1f))
private val HeadFloatYTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(0f, -4.2f, 0f, -4.2f, 0f))
private val HeadTurnTrack =
    AvatarKeyframeTrack(
        floatArrayOf(0f, 0.18f, 0.32f, 0.52f, 0.68f, 0.86f, 1f),
        floatArrayOf(0f, -3.8f, -2.3f, 3.5f, 3.8f, 0.7f, 0f),
    )
private val BackHairRotationTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(0f, 1.8f, -0.7f, -1.7f, 0f))
private val BunBounceRotationTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(0f, 4.2f, -1.5f, -3.8f, 0f))
private val BunStretchScaleXTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(1f, 0.98f, 1f, 1.02f, 1f))
private val BunStretchScaleYTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(1f, 1.025f, 1f, 0.985f, 1f))
private val FaceIdleXTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(0f, -2f, 0f, 2f, 0f))
private val FaceIdleYTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(0f, -0.7f, 0f, 0.3f, 0f))
private val EyeBlinkScaleYTrack =
    AvatarKeyframeTrack(
        floatArrayOf(
            0f,
            0.235f,
            0.246f,
            0.257f,
            0.271f,
            0.66f,
            0.671f,
            0.682f,
            0.696f,
            0.73f,
            0.741f,
            0.752f,
            0.766f,
            1f,
        ),
        floatArrayOf(1f, 1f, 0.09f, 0.09f, 1f, 1f, 0.09f, 0.09f, 1f, 1f, 0.09f, 0.09f, 1f, 1f),
    )
private val SmileRotationTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(0f, -1.2f, 0f, 1.2f, 0f))
private val FringeRotationTrack =
    AvatarKeyframeTrack(QuarterFractions, floatArrayOf(0f, 0.65f, -0.25f, -0.65f, 0f))
