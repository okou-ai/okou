package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign

/**
 * iOS `OkouEmptyState`: an empty, failed or unavailable screen or panel, as quiet as the Web's
 * `load-error.tsx`. A 24 dp muted glyph on a 52 dp `state-hover` circle, a 17 sp medium title, a 15
 * sp muted description, all at most 300 dp wide inside 24 dp of padding, 16 dp apart, and at most
 * one or two compact outline actions. It sets its own type and colors, so a parent never makes it
 * loud; a failed read is not an alarm, so it is never red. It fills the space it is offered and
 * centres in it. With [announce] the title is a polite live region, for a state that replaces
 * content the person was looking at. Material has no empty state, so it is ported.
 */
@Composable
fun OkouEmptyState(
    title: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    description: String? = null,
    announce: Boolean = false,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Box(modifier.fillMaxSize().padding(OkouSpace.xxl), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = OkouControl.emptyStateWidth),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            OkouEmptyStateMark(icon)
            Column(
                verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val tokens = LocalOkouColors.current.tokens
                Text(
                    title,
                    Modifier.semantics {
                        heading()
                        if (announce) liveRegion = LiveRegionMode.Polite
                    },
                    color = tokens.foreground,
                    style = OkouEmptyStateDefaults.titleStyle,
                )
                if (description != null) {
                    Text(
                        description,
                        color = tokens.mutedForeground,
                        style = OkouEmptyStateDefaults.descriptionStyle,
                    )
                }
            }
            if (actions != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm), content = actions)
            }
        }
    }
}

/** The empty state's glyph on its soft circle; decorative, the title names the state. */
@Composable
fun OkouEmptyStateMark(@DrawableRes icon: Int, modifier: Modifier = Modifier) {
    val tokens = LocalOkouColors.current.tokens
    Box(
        modifier.size(OkouControl.emptyStateMark).background(tokens.stateHover, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.emptyState),
            tint = tokens.mutedForeground,
        )
    }
}

/** The empty state's type, shared with layouts that place its parts themselves. */
object OkouEmptyStateDefaults {
    /** iOS Body, medium, centred. */
    val titleStyle: TextStyle
        @Composable
        @ReadOnlyComposable
        get() =
            OkouStatusType.body.copy(fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)

    /** iOS Subheadline, centred; drawn in `muted-foreground`. */
    val descriptionStyle: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = OkouStatusType.subheadline.copy(textAlign = TextAlign.Center)
}
