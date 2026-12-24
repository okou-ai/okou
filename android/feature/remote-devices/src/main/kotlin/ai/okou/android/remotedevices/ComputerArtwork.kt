package ai.okou.android.remotedevices

import ai.okou.android.feature.remotedevices.R
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** iOS `ComputerLabel`'s picture width in a directory row. */
internal val ComputerRowPictureWidth = 56.dp
/** iOS `ComputerDetails`' picture width over the computer's name. */
internal val ComputerDetailPictureWidth = 112.dp
/** Every picture is drawn on the same canvas, so a row's outline is known before its computer. */
internal const val COMPUTER_PICTURE_RATIO = 360f / 261f
private const val COMPUTER_SETUP_PICTURE_RATIO = 720f / 440f

/**
 * iOS `ComputerImage`: the computer in color, by what it is. The picture is decorative; the name
 * and status beside it say which computer it is.
 */
@Composable
internal fun ComputerPicture(device: RemoteDeviceItem, width: Dp, modifier: Modifier = Modifier) {
    if (device.isAndroidHost) {
        // The pictures are of computers; a phone keeps their canvas and shows its own glyph.
        Box(
            modifier.width(width).aspectRatio(COMPUTER_PICTURE_RATIO),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(device.iconResource()),
                contentDescription = null,
                modifier = Modifier.size(width / 2),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    Image(
        painterResource(device.picture()),
        contentDescription = null,
        modifier = modifier.width(width).aspectRatio(COMPUTER_PICTURE_RATIO),
    )
}

/** iOS `ComputerSetup`'s pictures: Okou setting up a Mac, or the server a Linux host stands for. */
@Composable
internal fun ComputerSetupPicture(linux: Boolean, modifier: Modifier = Modifier) {
    Image(
        painterResource(
            if (linux) R.drawable.okou_computer_server else R.drawable.okou_computer_setup,
        ),
        contentDescription = null,
        modifier =
            if (linux) {
                modifier
                    .height(100.dp)
                    .aspectRatio(COMPUTER_PICTURE_RATIO, matchHeightConstraintsFirst = true)
            } else {
                modifier
                    .widthIn(max = 208.dp)
                    .fillMaxWidth()
                    .aspectRatio(COMPUTER_SETUP_PICTURE_RATIO)
                    .heightIn(max = 144.dp)
            },
        contentScale = ContentScale.Fit,
    )
}

@DrawableRes
internal fun RemoteDeviceItem.picture(): Int =
    when {
        sharedWithMe -> R.drawable.okou_computer_display
        software?.product == RemoteDeviceSoftwareProduct.DESKTOP ->
            if (displayName.contains("mac mini", ignoreCase = true)) R.drawable.okou_computer_mini
            else R.drawable.okou_computer_mac
        software?.product == RemoteDeviceSoftwareProduct.NODE -> R.drawable.okou_computer_server
        else -> R.drawable.okou_computer_display
    }
