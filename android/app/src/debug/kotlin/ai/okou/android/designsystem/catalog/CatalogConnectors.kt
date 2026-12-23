package ai.okou.android.designsystem.catalog

import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.identity.OkouLogoTile
import ai.okou.android.designsystem.components.selectionandinput.OkouAddIndicator
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight

/**
 * iOS `OkouCatalogConnectorsPage`: the directory's category chips over its cards, one to add and
 * one already connected, built from the components the connector directory uses. The cards are
 * flat: `card` with a hairline edge, no shadow.
 */
@Composable
internal fun CatalogConnectors() {
    var category by remember { mutableStateOf("All") }
    OkouCatalogPage(CatalogPage.Connectors) {
        OkouCatalogSection("Directory", source = "Okou, over Material 3 · FilterChip") {
            WorkspaceFilterRow(
                options = listOf("All", "Documents", "Engineering"),
                selected = category,
                role = Role.RadioButton,
                label = { it },
                onSelect = { category = it },
            )
            for (added in listOf(false, true)) {
                ConnectorCard(added)
            }
        }
    }
}

/**
 * A directory card: the 44 dp logo tile, the name in body medium over one or two lines of footnote,
 * and the add control, 12 dp apart on the card surface (16 dp leading, the control's 12 dp from the
 * trailing edge, 12 dp above and below).
 */
@Composable
private fun ConnectorCard(added: Boolean) {
    val tokens = LocalOkouColors.current.tokens
    val shape = RoundedCornerShape(OkouRadius.card)
    Row(
        Modifier.fillMaxWidth()
            .background(tokens.card, shape)
            .border(OkouSpace.hairline, tokens.border, shape)
            .padding(start = OkouSpace.lg, end = OkouSpace.six)
            .padding(vertical = OkouSpace.md)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OkouLogoTile(size = OkouControl.logoTile) {
            Icon(
                painterResource(UiR.drawable.okou_ic_plug),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.standard),
                tint = tokens.mutedForeground,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(OkouSpace.two)) {
            Text(
                "Connector",
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            )
            Text(
                if (added) "Connected" else "What it lets Okou do, in two lines at most.",
                color = tokens.mutedForeground,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        OkouAddIndicator(isAdded = added)
    }
}
