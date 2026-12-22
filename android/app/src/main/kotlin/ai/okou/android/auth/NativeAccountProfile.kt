package ai.okou.android.auth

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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clerk.api.Clerk
import com.clerk.api.user.fullName
import com.clerk.ui.R as ClerkR
import com.clerk.ui.userprofile.UserProfileView

@Composable
internal fun NativeAccountProfile(onDismiss: () -> Unit) {
    val background = MaterialTheme.colorScheme.background
    BoxWithConstraints(Modifier.fillMaxSize().background(background).safeDrawingPadding()) {
        // Clerk's root cannot scroll, but the nested lazy lists need bounded constraints.
        val height = accountProfileHeight(constraints.maxWidth)
        Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).height(height)) {
            UserProfileView(clerkTheme = okouClerkTheme(muted = background), onDismiss = onDismiss)
        }
    }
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

    fun textHeight(text: String, style: TextStyle, reserved: Dp = 0.dp): Dp =
        with(density) {
            val width = (widthPx - reserved.roundToPx()).coerceAtLeast(1)
            measurer
                .measure(text, style, constraints = Constraints(maxWidth = width))
                .size
                .height
                .toDp()
        }

    // The centered title has an 80dp slot on either side. The avatar is 96dp.
    val toolbar =
        16.dp + maxOf(48.dp, textHeight(stringResource(ClerkR.string.account), title, 160.dp))
    val name = user?.fullName()?.takeIf { it.isNotBlank() }
    val username = user?.username?.takeIf { it.isNotBlank() }
    val header = 32.dp + 96.dp + 12.dp + 32.dp + 1.dp
    val identity = (name ?: username)?.let { textHeight(it, title) } ?: 0.dp
    val subtitle =
        if (name != null && username != null) 4.dp + textHeight(username, type.bodyMedium) else 0.dp
    val edit = 8.dp + 48.dp

    // Each row has two 24dp gutters, an 18dp icon, a 16dp gap, vertical padding and a divider.
    fun row(text: String) = 32.dp + maxOf(18.dp, textHeight(text, label, 82.dp)) + 1.dp
    val profile =
        row(stringResource(ClerkR.string.manage_account)) +
            row(stringResource(ClerkR.string.security))
    var accounts = row(stringResource(ClerkR.string.sign_out)) + 1.dp
    if (multiSession) {
        accounts += row(stringResource(ClerkR.string.add_account))
        if (sessions.size > 1) accounts += row(stringResource(ClerkR.string.switch_account))
    }

    val footer =
        when {
            Clerk.shouldShowDevelopmentModeWarning -> {
                val bottom = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
                118.dp + maxOf(0.dp, bottom - 26.dp)
            }
            Clerk.isBranded ->
                maxOf(14.dp, textHeight(stringResource(ClerkR.string.secured_by), type.bodyMedium))
            else -> 0.dp
        }
    return toolbar +
        header +
        identity +
        subtitle +
        edit +
        profile +
        16.dp +
        accounts +
        32.dp +
        footer
}
