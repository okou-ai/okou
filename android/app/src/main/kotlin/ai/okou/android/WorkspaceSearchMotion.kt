package ai.okou.android

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility

internal const val WorkspaceSearchMotionMillis = 250
private const val ExitMillis = 90
private val Accelerating = CubicBezierEasing(0.3f, 0f, 1f, 1f)
private val Decelerating = CubicBezierEasing(0f, 0f, 0f, 1f)

internal fun workspaceSearchFadeIn(millis: Int, delay: Int) =
    fadeIn(tween(millis, delay, Decelerating))

internal fun workspaceSearchFadeOut() = fadeOut(tween(ExitMillis, easing = Accelerating))

// AnimatedContent keeps both destinations composed. Only the target owns interaction and feedback.
internal val LocalWorkspacePaneInteractive = staticCompositionLocalOf { true }

@Composable
internal fun WorkspacePaneLayer(
    interactive: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val current = rememberUpdatedState(interactive)
    val focus = LocalFocusManager.current
    var hasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(interactive) {
        if (!interactive && hasFocus) focus.clearFocus(force = true)
    }
    val semantics =
        if (interactive) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() }
    Box(
        modifier
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (!current.value) event.changes.forEach { it.consume() }
                    }
                }
            }
            .then(semantics)
            .onFocusChanged { hasFocus = it.hasFocus }
            .focusProperties {
                canFocus = false
                if (!interactive) onEnter = { cancelFocusChange() }
            }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(
            LocalWorkspacePaneInteractive provides interactive,
            content = content,
        )
    }
}

@Composable
internal fun WorkspaceSearchPane(
    transition: Transition<Boolean>?,
    modifier: Modifier,
    toolbar: @Composable (Transition<Boolean>) -> Unit,
    content: @Composable (search: Boolean) -> Unit,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (transition == null) {
            content(false)
        } else {
            toolbar(transition)
            transition.AnimatedContent(
                modifier = Modifier.fillMaxSize(),
                transitionSpec = {
                    (workspaceSearchFadeIn(
                            WorkspaceSearchMotionMillis - ExitMillis,
                            ExitMillis,
                        ) togetherWith workspaceSearchFadeOut())
                        .using(null)
                },
            ) { search ->
                WorkspacePaneLayer(search == transition.targetState, Modifier.fillMaxSize()) {
                    content(search)
                }
            }
        }
    }
}
