package ai.okou.android.designsystem.catalog

import ai.okou.android.R
import ai.okou.android.SettingsRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouActionRow
import ai.okou.android.designsystem.components.listsandrows.OkouChatRowLabel
import ai.okou.android.designsystem.components.listsandrows.OkouChatStatusColumn
import ai.okou.android.designsystem.components.listsandrows.OkouChatTrailing
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowIcon
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.components.listsandrows.OkouToggleRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningBadge
import ai.okou.android.designsystem.components.statusandfeedback.OkouUnreadBadge
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R as SettingsR
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The Lists & rows page, mirroring iOS `OkouCatalogListsPage` (Grouped rows, Chat rows, Action
 * rows), then the grouped row kinds Android's Settings and sheets use (toggles and checkmark
 * choices), built from the same parts. The account rows are on the Sign-in & account page.
 */
@Composable
internal fun CatalogListsAndRows() {
    OkouCatalogPage(CatalogPage.ListsAndRows) {
        OkouCatalogSection("Grouped rows", source = "Material 3 · Card, ListItem") {
            GroupedRowsSample()
        }
        OkouCatalogSection("Chat rows", source = "Okou") { ChatRowsSample() }
        OkouCatalogSection("Action rows", source = "Okou") { ActionRowsSample() }
        OkouCatalogSection(
            "Toggle & choice rows",
            source = "Okou, over Material 3 · Switch",
        ) {
            ToggleAndChoiceSamples()
        }
    }
}

/**
 * The iOS sample card on the page canvas: `OkouSurfaceStyle`, the card colour at the card radius
 * with a hairline border (on the grouped ground the product drops the border and uses 26 dp
 * corners, [OkouInsetGroup]'s defaults).
 */
@Composable
private fun CatalogCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val okou = LocalOkouColors.current
    OkouInsetGroup(
        modifier,
        color = okou.tokens.card,
        shape = RoundedCornerShape(OkouRadius.card),
        border = BorderStroke(OkouSpace.hairline, okou.tokens.border),
        content = content,
    )
}

@Composable
private fun GroupedRowsSample() {
    OkouSectionHeader("Section header", inset = 0.dp)
    CatalogCard {
        SettingsRow(
            title = "Notifications",
            value = "On",
            leading = { OkouRowIcon(UiR.drawable.okou_ic_notifications) },
        )
        OkouInsetDivider()
        SettingsRow(
            title = "Language",
            value = "English",
            leading = { OkouRowIcon(SettingsR.drawable.ic_translate) },
        )
        OkouInsetDivider()
        SettingsRow(
            title = "Build Mac",
            value = "Off",
            leading = { OkouRowIcon(UiR.drawable.okou_ic_computer) },
            supportingText = "Desktop",
        )
    }
    OkouSectionNote(
        "Footer notes explain the card above in supporting text.",
        inset = 0.dp,
    )
}

/**
 * As the inbox draws them: status emoji, the quiet glyph and the trailing states in their order
 * (working, muted, unread, draft, pinned). A working chat with a draft shows its spinner; the draft
 * returns once the run ends. Folded projects lead: one with an unread chat badges its folder with
 * the dot, one with only a working chat with the spinner, their chevrons in line with the chats'
 * marks.
 */
@Composable
private fun ChatRowsSample() {
    Column(
        Modifier.fillMaxWidth()
            .background(LocalOkouColors.current.tokens.sidebar)
            .padding(horizontal = OkouSpace.lg),
    ) {
        FoldedProjectRow("Mobile", unread = true)
        FoldedProjectRow("Illustrations", unread = false)
        OkouChatRowLabel(
            "Launch checklist",
            trailing = OkouChatTrailing.Pinned,
            stateDescription = "Pinned",
        ) {
            OkouChatStatusColumn(null)
        }
        OkouChatRowLabel(
            "!36076 Share in two steps",
            trailing = OkouChatTrailing.Working,
            stateDescription = "Done, working",
        ) {
            OkouChatStatusColumn("✅")
        }
        OkouChatRowLabel(
            "!45375 Sidebar entries open in one tap",
            trailing = OkouChatTrailing.Unread,
            unread = true,
            stateDescription = "Done, unread",
        ) {
            OkouChatStatusColumn("✅")
        }
        OkouChatRowLabel(
            "Competitor research",
            trailing = OkouChatTrailing.Muted,
            stateDescription = "Muted",
        ) {
            OkouChatStatusColumn(null)
        }
        OkouChatRowLabel(
            "Release notes",
            trailing = OkouChatTrailing.Draft,
            stateDescription = "Draft",
        ) {
            OkouChatStatusColumn(null)
        }
        OkouChatRowLabel("Design tokens review") { OkouChatStatusColumn(null) }
        OkouChatRowLabel("A chat in a section without statuses")
    }
}

/** A folded project: the badged folder in the status column, its name, the fold chevron. */
@Composable
private fun FoldedProjectRow(name: String, unread: Boolean) {
    val okou = LocalOkouColors.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = OkouControl.listRow),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.ten),
    ) {
        Box(Modifier.width(OkouControl.statusColumn), contentAlignment = Alignment.CenterStart) {
            OkouUnreadBadge(visible = unread) {
                OkouRunningBadge(visible = !unread) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_folder),
                        null,
                        Modifier.size(OkouIconSize.standard),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Text(
            name,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            painterResource(UiR.drawable.okou_ic_expand_more),
            null,
            Modifier.size(OkouIconSize.standard).rotate(-90f),
            tint = okou.quietMark,
        )
    }
}

@Composable
private fun ActionRowsSample() {
    // As iOS, the rows' own 16 dp inset bleeds into the page margin so their marks keep the
    // page's edge.
    Column(Modifier.fillMaxWidth().bleed(OkouListDefaults.RowEdge)) {
        OkouActionRow("All photos", UiR.drawable.okou_ic_images, onClick = {})
        OkouActionRow(
            "Connectors",
            UiR.drawable.okou_ic_plug,
            onClick = {},
            trailing = {
                Text(
                    "Confirm settings",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
        )
        OkouActionRow("Clear draft", R.drawable.ic_delete, onClick = {}, destructive = true)
    }
}

/**
 * The grouped row kinds Settings and grouped sheets add, from the same parts, on the grouped ground
 * where the product draws them: a row that opens a page, Material's Switch in a toggle row, and
 * iOS's checkmark for a choice, with or without a line that explains it.
 */
@Composable
private fun ToggleAndChoiceSamples() {
    var shareWithAi by remember { mutableStateOf(true) }
    var appearance by remember { mutableStateOf("System") }
    var speed by remember { mutableStateOf("Standard") }
    GroupedGround {
        OkouInsetGroup {
            SettingsRow(
                title = "Subscriptions",
                onClick = {},
                leading = { OkouRowIcon(UiR.drawable.okou_ic_memory) },
                value = "Plus",
            )
            OkouInsetDivider()
            OkouToggleRow(
                "Share with AI services",
                checked = shareWithAi,
                onCheckedChange = { shareWithAi = it },
                leading = { OkouRowIcon(UiR.drawable.okou_ic_share) },
            )
            OkouInsetDivider()
            OkouToggleRow(
                "Weekly summary",
                checked = null,
                onCheckedChange = null,
                detail = "The switch appears once the setting has loaded",
                leading = { OkouRowIcon(UiR.drawable.okou_ic_settings) },
            )
        }
    }
    CatalogSampleLabel("One choice")
    GroupedGround {
        OkouInsetGroup(Modifier.selectableGroup()) {
            listOf("System", "Light", "Dark").forEachIndexed { index, option ->
                if (index > 0) OkouInsetDivider(startInset = OkouListDefaults.DividerInset)
                OkouCheckRow(
                    option,
                    selected = appearance == option,
                    onClick = { appearance = option },
                )
            }
        }
    }
    CatalogSampleLabel("Choices that explain themselves")
    GroupedGround {
        OkouInsetGroup(Modifier.selectableGroup()) {
            OkouCheckRow(
                "Standard",
                selected = speed == "Standard",
                detail = "Included in your plan",
                onClick = { speed = "Standard" },
            )
            OkouInsetDivider(startInset = OkouListDefaults.DividerInset)
            OkouCheckRow(
                "Fast",
                selected = speed == "Fast",
                detail = "Uses more credits",
                onClick = { speed = "Fast" },
            )
            OkouInsetDivider(startInset = OkouListDefaults.DividerInset)
            OkouCheckRow(
                "Unavailable",
                selected = false,
                enabled = false,
                detail = "Not in this plan",
                onClick = {},
            )
        }
    }
}

/** The grouped ground behind grouped cards, as a Settings page or grouped sheet shows them. */
@Composable
internal fun GroupedGround(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .background(
                LocalOkouColors.current.groupedBackground,
                RoundedCornerShape(OkouRadius.card),
            )
            .padding(OkouSpace.lg),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
        content = content,
    )
}

/** SwiftUI's negative horizontal padding: lays the content [amount] past both side edges. */
private fun Modifier.bleed(amount: Dp): Modifier = layout { measurable, constraints ->
    val extra = (amount * 2).roundToPx()
    val width = constraints.maxWidth + extra
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra / 2, 0) }
}
