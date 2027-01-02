package ai.okou.android.designsystem.catalog

import ai.okou.android.auth.WorkspaceHeaderLabel
import ai.okou.android.auth.WorkspaceLogo
import ai.okou.android.auth.workspaceTextureCrop
import ai.okou.android.chat.OkouAvatar
import ai.okou.android.chat.rememberReplyAvatarPlayback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.identity.OkouLogoTile
import ai.okou.android.designsystem.components.identity.OkouProfileAvatar
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.feature.workspaceselection.R as SelectionR
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/**
 * The Identity page, mirroring iOS `OkouCatalogIdentityPage`: Okou at the sizes the app draws it,
 * its moods, people, workspaces and partner logos. All are Okou's branded marks (no Material
 * equivalent); the glass workspace button is drawn flat and opaque, as Android has no glass.
 */
@Composable
internal fun CatalogIdentity() {
    val okou = LocalOkouColors.current
    OkouCatalogPage(CatalogPage.Identity) {
        OkouCatalogSection("Okou", source = "Okou") {
            Row(
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.Bottom,
            ) {
                for (size in OkouSizes) {
                    OkouAvatar(size, playback = rememberReplyAvatarPlayback())
                }
                OkouAvatar(OkouAvatarSize.greeting)
            }
            Text(
                "Okou always moves; still holds the mood's best frame, as Reduce Motion does.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        OkouCatalogSection("Okou's moods") {
            CatalogAdaptiveGrid(
                OkouMoods,
                minColumn = 72.dp,
                rowSpacing = OkouSpace.md,
                columnSpacing = OkouSpace.md,
            ) { (name, frame) ->
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                ) {
                    OkouAvatar(OkouAvatarSize.greeting, still = frame)
                    Text(
                        name,
                        color = okou.tokens.mutedForeground,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        OkouCatalogSection("People", source = "Okou") {
            Row(
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OkouProfileAvatar("T", OkouControl.minimumTarget)
                OkouProfileAvatar("T", OkouAvatarSize.account)
            }
        }
        OkouCatalogSection("Workspaces", source = "Okou") {
            CatalogAdaptiveGrid(
                WorkspaceTextures,
                minColumn = 56.dp,
                rowSpacing = OkouSpace.sm,
            ) { texture ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Image(
                        painterResource(texture),
                        contentDescription = null,
                        modifier =
                            Modifier.size(WorkspaceTextureSize)
                                .clip(RoundedCornerShape(WorkspaceTextureSize / 4)),
                        contentScale = workspaceTextureCrop,
                    )
                }
            }
            CatalogSampleLabel("With its monogram, in a list and in the chat list's header")
            Row(
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WorkspaceLogo("catalog", "Max & Zoe, Inc", null, OkouAvatarSize.account)
                WorkspaceHeaderLabel("catalog", "Max & Zoe, Inc", null, OkouControl.minimumTarget)
            }
        }
        OkouCatalogSection("Partner logos", source = "Okou") {
            Row(
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (size in listOf(OkouControl.logoTile, OkouControl.logoTileLarge)) {
                    OkouLogoTile(size) {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_plug),
                            contentDescription = null,
                            modifier = Modifier.size(OkouIconSize.standard),
                            tint = okou.tokens.mutedForeground,
                        )
                    }
                }
            }
        }
    }
}

private val OkouSizes = listOf(OkouIconSize.menu, OkouAvatarSize.message, OkouAvatarSize.greeting)

/** The moods Android ships as frames; iOS draws twenty more from its mood set. */
private val OkouMoods =
    listOf(
        "idle" to ConversationR.drawable.okou_ic_idle_avatar,
        "failed" to ConversationR.drawable.okou_ic_reply_failed,
        "stopped" to ConversationR.drawable.okou_ic_reply_stopped,
    )

private val WorkspaceTextureSize = 40.dp

/** The Web's workspace colorways, in `workspace-logo.ts` order. */
private val WorkspaceTextures =
    listOf(
        SelectionR.drawable.okou_avatar_texture_dash_pink_pink,
        SelectionR.drawable.okou_avatar_texture_dash_coral_red,
        SelectionR.drawable.okou_avatar_texture_drop_lightblue_blue,
        SelectionR.drawable.okou_avatar_texture_drop_blue_navy,
        SelectionR.drawable.okou_avatar_texture_loop_yellow_orange,
        SelectionR.drawable.okou_avatar_texture_loop_orange_amber,
        SelectionR.drawable.okou_avatar_texture_stripe_lime_green,
        SelectionR.drawable.okou_avatar_texture_stripe_teal_pine,
    )
