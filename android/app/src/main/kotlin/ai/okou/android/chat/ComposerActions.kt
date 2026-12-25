package ai.okou.android.chat

import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import ai.okou.android.settings.ModelProvider
import ai.okou.android.settings.modelProviderIcon
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/** What the composer's last control does now (iOS `ChatComposerPrimaryAction`). */
internal enum class ComposerPrimaryRole {
    Send,
    Stop,
    AcceptFollowup,
}

/** iOS: `easeOut` over 0.18 s as the control changes what it does. */
private const val PrimaryRoleMillis = 180

/** Secondary controls inside the composer (iOS `.bordered`): the tonal layer over its fill. */
@Composable
private fun tonalControl(): Color {
    val okou = LocalOkouColors.current
    return okou.tonalFill.compositeOver(okou.composerFill)
}

/**
 * The composer's commit, one circle that changes what it does in place: an amber send, a coral stop
 * while a run can be stopped and the draft is empty, or a borderless tonal accept for the suggested
 * follow-up. An empty draft leaves send in the tonal disabled fill. [busy] shows a spinner in the
 * same circle while a stop is in flight.
 */
@Composable
internal fun ComposerPrimaryButton(
    role: ComposerPrimaryRole,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
) {
    val okou = LocalOkouColors.current
    val tokens = okou.tokens
    val tonalFill = tonalControl()
    val disabledFill = tonalFill
    val look = if (busy) null else role
    val transition = updateTransition(PrimaryLook(role, enabled || busy, look), "Composer action")
    val reduced = rememberReducedMotion()
    fun <T> spec(): FiniteAnimationSpec<T> =
        if (reduced) snap() else tween(PrimaryRoleMillis, easing = LinearOutSlowInEasing)
    // Only a change of role animates. A light or dark switch recolours the control at once.
    val amber = transition.animateFloat({ spec() }, "Send") { it.fill(ComposerPrimaryRole.Send) }
    val stop = transition.animateFloat({ spec() }, "Stop") { it.fill(ComposerPrimaryRole.Stop) }
    val accept =
        transition.animateFloat({ spec() }, "Accept") {
            it.fill(ComposerPrimaryRole.AcceptFollowup)
        }
    val arrow = transition.animateFloat({ spec() }, "Arrow") { it.glyph(ComposerPrimaryRole.Send) }
    val square =
        transition.animateFloat({ spec() }, "Square") { it.glyph(ComposerPrimaryRole.Stop) }
    val insert =
        transition.animateFloat({ spec() }, "Insert") {
            it.glyph(ComposerPrimaryRole.AcceptFollowup)
        }
    val targetContent =
        when {
            !(enabled || busy) -> tokens.mutedForeground
            role == ComposerPrimaryRole.Send -> okou.onPrimaryAction
            role == ComposerPrimaryRole.Stop -> tokens.interruptForeground
            else -> tokens.foreground
        }
    val label =
        stringResource(
            when (role) {
                ComposerPrimaryRole.Send -> UiR.string.composer_send
                ComposerPrimaryRole.Stop -> R.string.controls_stop
                ComposerPrimaryRole.AcceptFollowup -> R.string.composer_accept_followup
            },
        )
    val stopping = stringResource(R.string.composer_stopping)
    val focusEdge =
        when {
            !enabled -> MaterialTheme.colorScheme.onSurface
            role == ComposerPrimaryRole.Send -> okou.onPrimaryAction
            role == ComposerPrimaryRole.Stop -> tokens.interruptForeground
            else -> MaterialTheme.colorScheme.onSurface
        }
    WithButtonFocusOutline(focusEdge) {
        FilledIconButton(
            onClick = onClick,
            enabled = enabled,
            shape = CircleShape,
            colors =
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = Color.Transparent,
                    contentColor = targetContent,
                    disabledContainerColor = Color.Transparent,
                    disabledContentColor = targetContent,
                ),
            modifier =
                modifier.testTag("composer-primary").semantics {
                    contentDescription = label
                    if (busy) stateDescription = stopping
                },
        ) {
            Box(
                Modifier.fillMaxSize().drawBehind {
                    drawRect(
                        blend3(
                            disabledFill,
                            okou.primaryAction,
                            amber.value,
                            tokens.interrupt,
                            stop.value,
                            tonalFill,
                            accept.value,
                        ),
                    )
                },
                contentAlignment = Alignment.Center,
            ) {
                if (busy) {
                    OkouCircularProgressIndicator(
                        Modifier.size(OkouIconSize.inline).clearAndSetSemantics {},
                        color = targetContent,
                        strokeWidth = OkouSpace.two,
                    )
                } else {
                    // One canvas: a layer for each icon would split the button's accessibility
                    // label.
                    val arrowUp = painterResource(UiR.drawable.okou_ic_arrow_upward)
                    val stopSquare = painterResource(R.drawable.ic_stop)
                    val acceptArrow = painterResource(UiR.drawable.okou_ic_arrow_right_to_line)
                    Canvas(Modifier.size(OkouIconSize.toolbar)) {
                        val content =
                            blend3(
                                tokens.mutedForeground,
                                okou.onPrimaryAction,
                                amber.value,
                                tokens.interruptForeground,
                                stop.value,
                                tokens.foreground,
                                accept.value,
                            )
                        val tint = ColorFilter.tint(content)
                        fun glyph(painter: Painter, shown: Float, full: Float) {
                            if (shown <= 0f) return
                            val side = full * (.75f + .25f * shown)
                            val inset = (size.width - side) / 2f
                            translate(inset, inset) {
                                with(painter) { draw(Size(side, side), shown, tint) }
                            }
                        }
                        glyph(arrowUp, arrow.value, size.width)
                        glyph(stopSquare, square.value, OkouIconSize.inline.toPx())
                        glyph(acceptArrow, insert.value, size.width)
                    }
                }
            }
        }
    }
}

private data class PrimaryLook(
    val role: ComposerPrimaryRole,
    val filled: Boolean,
    val glyph: ComposerPrimaryRole?,
) {
    fun fill(candidate: ComposerPrimaryRole) = if (filled && role == candidate) 1f else 0f

    fun glyph(candidate: ComposerPrimaryRole) = if (glyph == candidate) 1f else 0f
}

/** [base] with each colour laid over it at its own weight. */
private fun blend3(
    base: Color,
    first: Color,
    firstWeight: Float,
    second: Color,
    secondWeight: Float,
    third: Color,
    thirdWeight: Float,
): Color {
    var result = base
    if (firstWeight > 0f) result = lerp(result, first, firstWeight)
    if (secondWeight > 0f) result = lerp(result, second, secondWeight)
    if (thirdWeight > 0f) result = lerp(result, third, thirdWeight)
    return result
}

/**
 * iOS `ComposerVoiceInputButton`: a plain microphone beside send. A tap records in the composer; a
 * hold records until release, over the page.
 */
@Composable
internal fun ComposerMicButton(
    capture: () -> VoiceCapture?,
    request: (holding: Boolean) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    composerSize: () -> IntSize = { IntSize.Zero },
) {
    var hold by remember { mutableStateOf<VoiceHold?>(null) }
    val activeHold = hold?.takeIf { it.capture === capture() }
    VoiceOverlay(activeHold, if (activeHold != null) composerSize() else IntSize.Zero)
    val label = stringResource(R.string.voice_record)
    IconButton(
        onClick = { request(false) },
        enabled = enabled,
        colors =
            IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        modifier =
            modifier
                .size(OkouControl.minimumTarget)
                .testTag("composer-mic")
                .semantics { contentDescription = label }
                .voiceGesture(capture, request, enabled) { hold = it },
    ) {
        Icon(
            painterResource(R.drawable.ic_mic),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.toolbar),
        )
    }
}

/** What the composer's model control shows (iOS `OkouComposerModelMark`). */
internal data class ComposerModelMark(
    @DrawableRes val icon: Int,
    /** Company marks are solid, so they sit a little smaller than the stroked icons beside them. */
    val company: Boolean,
    /** Okou's own mark, always in the brand yellow. */
    val brand: Boolean = false,
)

internal fun composerModelMark(picker: ChatModelPickerState?): ComposerModelMark {
    val choice = picker?.choice
    return when {
        picker == null -> ComposerModelMark(UiR.drawable.okou_ic_cpu, company = false)
        picker.selectedId == null ->
            ComposerModelMark(
                modelProviderIcon(ModelProvider.BUILT_IN),
                company = false,
                brand = true,
            )
        choice == null -> ComposerModelMark(UiR.drawable.okou_ic_cpu, company = false)
        else ->
            ComposerModelMark(
                modelProviderIcon(choice.provider),
                company = choice.provider != ModelProvider.BUILT_IN,
                brand = choice.provider == ModelProvider.BUILT_IN,
            )
    }
}

/**
 * iOS `ChatModelPickerButton`: the chosen model's mark in the open composer's toolbar, with a badge
 * while its settings need attention.
 */
@Composable
internal fun ComposerModelButton(
    mark: ComposerModelMark,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    needsAttention: Boolean = false,
) {
    val okou = LocalOkouColors.current
    val name = stringResource(R.string.composer_model_settings)
    val attention = stringResource(R.string.composer_model_attention)
    IconButton(
        onClick = onClick,
        enabled = enabled,
        colors =
            IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        modifier =
            modifier.size(OkouControl.minimumTarget).testTag("composer-model").semantics {
                contentDescription = name
                stateDescription = if (needsAttention) "$label, $attention" else label
            },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painterResource(mark.icon),
                contentDescription = null,
                modifier =
                    Modifier.size(
                        if (mark.company) OkouIconSize.toolbarMark else OkouIconSize.toolbar,
                    ),
                tint = if (mark.brand && enabled) okou.primaryAction else LocalContentColor.current,
            )
            if (needsAttention)
                Icon(
                    painterResource(UiR.drawable.okou_ic_circle_alert),
                    contentDescription = null,
                    modifier =
                        Modifier.align(Alignment.TopEnd)
                            .offset(x = 10.dp, y = (-10).dp)
                            .size(OkouIconSize.badge),
                    tint = okou.warning,
                )
        }
    }
}

/** A tonal circle inside the surface: the tray's "Transcribe recording". */
@Composable
internal fun ComposerBorderedButton(
    @DrawableRes icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        colors =
            IconButtonDefaults.filledIconButtonColors(
                containerColor = tonalControl(),
                contentColor = LocalOkouColors.current.tokens.foreground,
            ),
        modifier = modifier,
    ) {
        Icon(painterResource(icon), label, Modifier.size(OkouIconSize.toolbar))
    }
}
