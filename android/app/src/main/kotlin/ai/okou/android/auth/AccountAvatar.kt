package ai.okou.android.auth

import ai.okou.android.designsystem.components.identity.OkouProfileAvatar
import ai.okou.android.designsystem.components.identity.okouAccountInitial
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp

/** The signed-in account, for the avatar that opens Settings. */
internal val LocalWorkspaceAccount = staticCompositionLocalOf<NativeAccount?> { null }

/**
 * The signed-in person's avatar, as Web's `UserAvatar` shows it: the account's picture, uploaded or
 * generated, or the initial of their name or email when it cannot load. A photo on its way shows
 * the neutral tile, so the initial never flashes before it.
 */
@Composable
internal fun AccountAvatar(account: NativeAccount?, size: Dp, modifier: Modifier = Modifier) {
    val photo = account?.imageUrl
    val name = account?.name
    val email = account?.email
    var failed by remember(photo) { mutableStateOf(false) }
    val initial = remember(name, email) { okouAccountInitial(name, email) }
    OkouProfileAvatar(
        initial = initial,
        size = size,
        modifier = modifier,
        image =
            if (photo != null && !failed) {
                {
                    UploadedIdentityImage(photo, Modifier.matchParentSize()) {
                        if (it == IdentityUpload.Failed) failed = true
                    }
                }
            } else null,
    )
}
