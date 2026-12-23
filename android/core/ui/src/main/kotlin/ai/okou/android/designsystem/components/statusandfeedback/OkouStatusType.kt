package ai.okou.android.designsystem.components.statusandfeedback

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

/**
 * The iOS type roles the status components set, at their iOS point sizes (1 pt = 1 sp) on the
 * theme's Geist. Line heights are Geist's natural 1.3 em, rounded: iOS `OkouBanner` measures one
 * footnote line as 18 pt.
 */
internal object OkouStatusType {
    /** iOS Body, 17 pt. */
    val body: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 22.sp)

    /** iOS Subheadline, 15 pt. */
    val subheadline: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp)

    /** iOS Footnote, 13 pt. */
    val footnote: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)

    /** iOS Caption, 12 pt. */
    val caption: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp)
}
