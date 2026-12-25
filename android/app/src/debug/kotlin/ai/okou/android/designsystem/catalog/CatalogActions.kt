package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionSurface
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouButtonDefaults
import ai.okou.android.designsystem.components.actions.OkouCloseButton
import ai.okou.android.designsystem.components.actions.OkouFloatingCapsule
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.chatlist.R as ChatListR
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/**
 * The Actions page, mirroring iOS `OkouCatalogActionsPage` section for section (Buttons, Compact
 * pair, Swipe actions), then the rest of the Actions group on Android: the text action, the
 * capsule, the close button and the floating controls.
 */
@Composable
internal fun CatalogActions() {
    OkouCatalogPage(CatalogPage.Actions) {
        OkouCatalogSection("Buttons", source = "Material 3 · Button, FilledTonalButton") {
            FullWidthAction("Continue", OkouActionTreatment.Primary) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_open_in_new),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.standard),
                )
            }
            FullWidthAction("Secondary action", OkouActionTreatment.Outline)
            FullWidthAction("Unavailable", OkouActionTreatment.Primary, enabled = false)
            OkouActionSurface(
                onClick = {},
                modifier = Modifier.fillMaxWidth(),
                treatment = OkouActionTreatment.Outline,
                pending = true,
                announcePending = false,
                contentPadding = OkouButtonDefaults.ContentPadding,
                isCompact = false,
                isCapsule = false,
            ) {
                OkouCircularProgressIndicator(
                    Modifier.size(OkouIconSize.standard),
                    color = LocalContentColor.current,
                    strokeWidth = OkouSpace.two,
                )
                Spacer(Modifier.size(OkouSpace.sm))
                Text("Working…")
            }
            FullWidthAction("Remove", OkouActionTreatment.Outline, destructive = true)
        }
        OkouCatalogSection("Compact pair") {
            Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                OkouActionButton(
                    label = "Connect",
                    onClick = {},
                    modifier = Modifier.weight(1f),
                    treatment = OkouActionTreatment.Primary,
                    isCapsule = false,
                )
                OkouActionButton(
                    label = "Permissions",
                    onClick = {},
                    modifier = Modifier.weight(1f),
                    treatment = OkouActionTreatment.Outline,
                    isCapsule = false,
                )
            }
            CatalogSampleLabel("With a glyph, and working")
            Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                OkouActionButton(
                    label = "Connect",
                    onClick = {},
                    modifier = Modifier.weight(1f),
                    isCapsule = false,
                    leadingIcon = {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_add),
                            contentDescription = null,
                            modifier = Modifier.size(OkouButtonDefaults.IconSize),
                        )
                    },
                )
                OkouActionButton(
                    label = "Connecting…",
                    onClick = {},
                    modifier = Modifier.weight(1f),
                    treatment = OkouActionTreatment.Outline,
                    pending = true,
                    isCapsule = false,
                )
            }
        }
        OkouCatalogSection("Swipe actions", source = "Okou") {
            val okou = LocalOkouColors.current
            Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                SwipeActionSample(
                    "Mark as unread",
                    ChatListR.drawable.okou_ic_mark_chat_unread,
                    okou.swipeReadState,
                )
                SwipeActionSample(
                    "Archive",
                    ChatListR.drawable.okou_ic_archive,
                    okou.swipeNeutral,
                )
                SwipeActionSample("Delete chat", UiR.drawable.okou_ic_delete, okou.swipeDestructive)
            }
        }
        OkouCatalogSection("Text actions", source = "Material 3 · TextButton") {
            Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                OkouActionButton("Cancel", {}, treatment = OkouActionTreatment.Text)
                OkouActionButton(
                    "Delete",
                    {},
                    treatment = OkouActionTreatment.Text,
                    destructive = true,
                )
                OkouActionButton(
                    "Unavailable",
                    {},
                    enabled = false,
                    treatment = OkouActionTreatment.Text,
                )
            }
        }
        OkouCatalogSection("Capsule") {
            CatalogSampleLabel("As wide as its label")
            Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                OkouActionButton("Retry", {}, treatment = OkouActionTreatment.Outline)
                OkouActionButton("Save", {})
            }
            CatalogSampleLabel("As wide as its card")
            OkouActionButton(
                label = "Allow in this chat",
                onClick = {},
                modifier = Modifier.fillMaxWidth(),
                isCompact = false,
            )
            OkouActionButton(
                label = "Revoke access",
                onClick = {},
                modifier = Modifier.fillMaxWidth(),
                treatment = OkouActionTreatment.Outline,
                destructive = true,
                isCompact = false,
            )
        }
        OkouCatalogSection("Close", source = "Material 3 · IconButton") {
            OkouCloseButton(onClick = {})
        }
        OkouCatalogSection("Floating controls", source = "Okou, opaque in place of iOS glass") {
            Row(
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OkouFloatingIconButton(
                    icon = UiR.drawable.okou_ic_search,
                    contentDescription = "Search",
                    onClick = {},
                )
                OkouFloatingIconButton(
                    icon = UiR.drawable.okou_ic_more_vert,
                    contentDescription = "More",
                    onClick = {},
                )
                OkouFloatingIconButton(
                    icon = UiR.drawable.okou_ic_close,
                    contentDescription = "Dismiss",
                    onClick = {},
                    enabled = false,
                )
            }
            OkouFloatingCapsule(
                icon = UiR.drawable.okou_ic_edit_square,
                label = "New Message",
                onClick = {},
                modifier = Modifier.fillMaxWidth(),
            )
            OkouFloatingCapsule(
                icon = UiR.drawable.okou_ic_edit_square,
                label = "New Message",
                onClick = {},
                modifier = Modifier.fillMaxWidth(),
                enabled = false,
            )
        }
    }
}

/** One of the page's full-width iOS samples: the full-size action on the 14 dp corner. */
@Composable
private fun FullWidthAction(
    label: String,
    treatment: OkouActionTreatment,
    enabled: Boolean = true,
    destructive: Boolean = false,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    OkouActionButton(
        label = label,
        onClick = {},
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        treatment = treatment,
        destructive = destructive,
        isCompact = false,
        isCapsule = false,
        leadingIcon = leadingIcon,
    )
}

/** Swipe actions show only their icon; the title stays the accessible name. */
@Composable
private fun SwipeActionSample(title: String, @DrawableRes icon: Int, tint: Color) {
    Box(
        Modifier.height(OkouControl.minimumTarget)
            .background(tint, CircleShape)
            .padding(horizontal = OkouSpace.lg)
            .semantics { contentDescription = title },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.standard),
            tint = LocalOkouColors.current.tokens.onFilled,
        )
    }
}
