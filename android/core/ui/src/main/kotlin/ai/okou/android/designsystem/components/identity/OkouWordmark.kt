package ai.okou.android.designsystem.components.identity

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The wordmark asset's own proportions. */
private const val WordmarkRatio = 1933.84f / 512f

/**
 * iOS `OkouWordmark`: the brand's name as drawn, in the text colour, on every page before the app
 * itself. It is the page's brand and reads as the app's name.
 */
@Composable
fun OkouWordmark(modifier: Modifier = Modifier, width: Dp = 96.dp) {
    Icon(
        painterResource(R.drawable.okou_wordmark),
        contentDescription = stringResource(R.string.app_name),
        modifier = modifier.width(width).aspectRatio(WordmarkRatio),
        tint = LocalOkouColors.current.tokens.foreground,
    )
}
