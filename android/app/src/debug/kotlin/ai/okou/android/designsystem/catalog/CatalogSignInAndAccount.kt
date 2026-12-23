package ai.okou.android.designsystem.catalog

import ai.okou.android.auth.WorkspaceLogo
import ai.okou.android.designsystem.components.actions.OkouProviderButton
import ai.okou.android.designsystem.components.identity.OkouProfileAvatar
import ai.okou.android.designsystem.components.identity.okouAccountInitial
import ai.okou.android.designsystem.components.listsandrows.OkouAccountRow
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.OkouRowLeading
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/**
 * The rows that choose a workspace after sign-in, then the Settings account card. iOS's
 * `OkouCatalogSignInPage` also shows its provider buttons and email field; on Android the Clerk SDK
 * draws that screen, so the app has no such components.
 */
@Composable
internal fun CatalogSignInAndAccount() {
    OkouCatalogPage(CatalogPage.SignInAndAccount) {
        OkouCatalogSection("Choose a workspace", source = "Material 3 · OutlinedButton") {
            WorkspaceChoices()
        }
        OkouCatalogSection("Settings account", source = "Okou") {
            AccountCard()
        }
    }
}

@Composable
private fun WorkspaceChoices() {
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
        for ((id, name) in listOf("catalog" to "Max & Zoe, Inc", "catalog-2" to "Okou")) {
            OkouProviderButton(onClick = {}) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    WorkspaceLogo(id, name, null, OkouAvatarSize.workspace)
                    Text(name, Modifier.weight(1f))
                    OkouRowChevron()
                }
            }
        }
    }
}

/**
 * The account at the top of Settings and the workspace under it on the flat card surface (`card`,
 * hairline `border`, 20 dp corners), divided across the rows' text.
 */
@Composable
private fun AccountCard() {
    val tokens = LocalOkouColors.current.tokens
    val shape = RoundedCornerShape(OkouRadius.card)
    Column(
        Modifier.fillMaxWidth()
            .background(tokens.card, shape)
            .border(OkouSpace.hairline, tokens.border, shape),
    ) {
        OkouAccountRow("Tong Xing", detail = "tong@example.com") {
            OkouProfileAvatar(
                okouAccountInitial("Tong", "tong@example.com"),
                OkouAvatarSize.account,
            )
        }
        OkouInsetDivider(startInset = OkouListDefaults.DividerInsetWithAccount)
        OkouListItem(
            leadingContent = {
                OkouRowLeading(slot = OkouAvatarSize.account) {
                    WorkspaceLogo(
                        id = "catalog",
                        name = "Max & Zoe, Inc",
                        uploadedImageUrl = null,
                        size = OkouAvatarSize.account,
                    )
                }
            },
        ) {
            Text("Max & Zoe, Inc")
        }
    }
}
