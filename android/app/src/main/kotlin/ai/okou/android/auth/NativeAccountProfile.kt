package ai.okou.android.auth

import ai.okou.android.OkouNavRouteMetadataKey
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.scene.SceneInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import com.clerk.api.Clerk
import com.clerk.api.ui.ClerkColors
import com.clerk.api.ui.ClerkDesign
import com.clerk.api.ui.ClerkTheme
import com.clerk.api.ui.ClerkTypography
import com.clerk.api.user.fullName
import com.clerk.ui.R as ClerkR
import com.clerk.ui.userprofile.UserProfileView

@Composable
internal fun NativeAccountProfile(onDismiss: () -> Unit) {
    val background = MaterialTheme.colorScheme.background
    BoxWithConstraints(Modifier.fillMaxSize().background(background).safeDrawingPadding()) {
        // The overview and editor cannot scroll themselves. The nested lists need a finite
        // height, but should fill the window even when the overview is short.
        val overviewHeight = accountProfileHeight(constraints.maxWidth)
        val nested = clerkHandlesBack()
        val height = if (nested) maxOf(overviewHeight, maxHeight) else overviewHeight
        // Open the nested toolbar at the top and keep the overview's position for Back.
        val overviewScroll = rememberScrollState()
        val scroll = if (nested) rememberScrollState() else overviewScroll
        Box(Modifier.fillMaxWidth().verticalScroll(scroll).height(height)) {
            UserProfileView(
                clerkTheme =
                    accountProfileClerkTheme(
                        muted = background,
                        line = MaterialTheme.colorScheme.onSurface,
                    ),
                onDismiss = onDismiss,
            )
        }
    }
}

/** Okou's look for Clerk's account profile, passing [line] for the dividers between rows. */
@Composable
private fun accountProfileClerkTheme(muted: Color, line: Color): ClerkTheme {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val okou = LocalOkouColors.current
    return ClerkTheme(
        colors =
            ClerkColors(
                // Clerk shares primary between text actions (Add email) and filled buttons (Save).
                primary = okou.tokens.brandText,
                primaryForeground = colors.background,
                background = colors.background,
                foreground = colors.onBackground,
                input = okou.fieldFill.compositeOver(colors.background),
                inputForeground = colors.onSurface,
                muted = muted,
                mutedForeground = colors.onSurfaceVariant,
                border = line,
                ring = colors.onSurface,
                danger = colors.error,
                secondaryButtonBackground = okou.tonalFill.compositeOver(colors.background),
                secondaryButtonForeground = colors.onSurface,
                shadow = Color.Transparent,
            ),
        design = ClerkDesign(borderRadius = OkouRadius.control),
        typography =
            ClerkTypography(
                displaySmall = type.displaySmall,
                headlineLarge = type.headlineLarge,
                headlineMedium = type.headlineMedium,
                headlineSmall = type.headlineSmall,
                titleMedium = type.titleMedium,
                titleSmall = type.titleSmall,
                bodyLarge = type.bodyLarge,
                bodyMedium = type.bodyMedium,
                bodySmall = type.bodySmall,
                labelMedium = type.labelMedium,
                labelSmall = type.labelSmall,
            ),
    )
}

// Clerk 1.5.3 exposes no destination callback. The overview leaves Back to Okou, Security
// uses a nested NavDisplay and Manage account installs its own BackHandler.
@Composable
private fun clerkHandlesBack(): Boolean {
    val owner = checkNotNull(LocalNavigationEventDispatcherOwner.current)
    val history by owner.navigationEventDispatcher.history.collectAsStateWithLifecycle()
    val current = history.mergedHistory.getOrNull(history.currentIndex) ?: return false
    return current !is SceneInfo<*> || OkouNavRouteMetadataKey !in current.scene.metadata
}

// Clerk 1.5.3 puts all spare height between Security and the session actions. Measure the
// same strings at their actual widths so only the section gap goes to the weighted spacer.
@Composable
private fun accountProfileHeight(widthPx: Int): Dp {
    val user by Clerk.userFlow.collectAsStateWithLifecycle()
    val sessions by Clerk.sessionsFlow.collectAsStateWithLifecycle()
    val multiSession by Clerk.multiSessionModeIsEnabledFlow.collectAsStateWithLifecycle()
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer(cacheSize = 9)
    val type = MaterialTheme.typography
    // ClerkTypography has no titleLarge override.
    val title = remember { Typography().titleLarge.copy(fontWeight = FontWeight.Medium) }
    val label = type.bodyLarge.copy(fontWeight = FontWeight.Medium)
    // Compose rounds each spacer, padding edge and divider separately. Rounding their sum
    // moves the difference into Clerk's weighted gap and can change where labels wrap.
    fun px(size: Dp) = with(density) { size.roundToPx() }
    fun textHeight(text: String, style: TextStyle, reservedPx: Int = 0): Int {
        val width = (widthPx - reservedPx).coerceAtLeast(1)
        return measurer
            .measure(text, style, constraints = Constraints(maxWidth = width))
            .size
            .height
    }
    // Clerk splits the trailing slot into the action and a separate spacer.
    val titleInsets = px(80.dp) + px(74.dp) + px(6.dp)
    val toolbar =
        2 * px(8.dp) +
            maxOf(px(48.dp), textHeight(stringResource(ClerkR.string.account), title, titleInsets))
    val name = user?.fullName()?.takeIf { it.isNotBlank() }
    val username = user?.username?.takeIf { it.isNotBlank() }
    val divider = px(1.dp)
    val header = px(32.dp) + px(96.dp) + px(12.dp) + px(32.dp) + divider
    val identity = (name ?: username)?.let { textHeight(it, title) } ?: 0
    val subtitle =
        if (name != null && username != null) px(4.dp) + textHeight(username, type.bodyMedium)
        else 0
    val edit = px(8.dp) + px(48.dp)
    val icon = px(18.dp)
    val labelInsets = 2 * px(24.dp) + icon + px(16.dp)
    fun row(text: String) =
        2 * px(16.dp) + maxOf(icon, textHeight(text, label, labelInsets)) + divider
    val profile =
        row(stringResource(ClerkR.string.manage_account)) +
            row(stringResource(ClerkR.string.security))
    var accounts = row(stringResource(ClerkR.string.sign_out)) + divider
    if (multiSession) {
        accounts += row(stringResource(ClerkR.string.add_account))
        if (sessions.size > 1) accounts += row(stringResource(ClerkR.string.switch_account))
    }
    val footer =
        when {
            Clerk.shouldShowDevelopmentModeWarning -> {
                val bottom = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
                px(118.dp + maxOf(0.dp, bottom - 26.dp))
            }
            Clerk.isBranded ->
                maxOf(
                    px(14.dp),
                    textHeight(stringResource(ClerkR.string.secured_by), type.bodyMedium),
                )
            else -> 0
        }
    val actions = profile + px(16.dp) + accounts
    val height = toolbar + header + identity + subtitle + edit + actions + 2 * px(16.dp) + footer
    return with(density) { height.toDp() }
}
