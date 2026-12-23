package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouCloseButton
import ai.okou.android.designsystem.components.navigationandsearch.OkouNavigationBackButton
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchBar
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchBarDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchResultDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchResultRow
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchResultSupporting
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchSectionTitle
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetDragHandle
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBar
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBarIconButton
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyState
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow

/**
 * The Navigation & search page, mirroring iOS `OkouCatalogNavigationPage` (Search bar, Search
 * sheet), then the Android chrome the group owns: the themed Material top app bars with the
 * overflow menu, and the result rows with their section titles.
 */
@Composable
internal fun CatalogNavigationAndSearch() {
    var showsSearchPage by rememberSaveable { mutableStateOf(false) }
    OkouCatalogPage(CatalogPage.NavigationAndSearch) {
        OkouCatalogSection("Search bar", source = "Okou") {
            // The same capsule wraps the search page's native input.
            OkouSearchBar(prompt = "Search chats", onClick = {}, Modifier.fillMaxWidth())
        }
        OkouCatalogSection("Search sheet", source = "Material 3 · ModalBottomSheet") {
            // Workspace search's own parts: a fixed native field, the filter row, the result rows
            // and the empty state.
            OkouActionButton(
                label = "Open search sheet",
                onClick = { showsSearchPage = true },
                treatment = OkouActionTreatment.Outline,
            )
        }
        OkouCatalogSection("Search results", source = "Okou") {
            CatalogFrame { CatalogResultsSample() }
        }
        OkouCatalogSection("Top app bar", source = "Material 3 · TopAppBar") {
            CatalogFrame { CatalogTopAppBarSample() }
            CatalogSampleLabel("Over a file, with close")
            CatalogFrame {
                OkouTopAppBar(
                    "Preview",
                    centered = true,
                    navigationIcon = { OkouNavigationBackButton({}) },
                    actions = { OkouCloseButton({}) },
                    containerColor = MaterialTheme.colorScheme.surface,
                    windowInsets = WindowInsets(0),
                )
            }
        }
    }
    if (showsSearchPage) CatalogSearchSheet(onDismiss = { showsSearchPage = false })
}

/** Draws a sample's edge so a bar on the page colour reads as a sample. */
@Composable
private fun CatalogFrame(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(OkouSpace.hairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(content = content)
    }
}

@Composable
private fun CatalogTopAppBarSample() {
    var menu by remember { mutableStateOf(false) }
    OkouTopAppBar(
        "Settings",
        navigationIcon = { OkouNavigationBackButton({}) },
        actions = {
            Box {
                OkouTopAppBarIconButton(
                    UiR.drawable.okou_ic_more_vert,
                    "More actions",
                    onClick = { menu = true },
                )
                WorkspaceMenu(
                    expanded = menu,
                    items =
                        listOf(
                            WorkspaceMenuItem("Rename", UiR.drawable.okou_ic_pencil) {
                                menu = false
                            },
                            WorkspaceMenuItem("Share", UiR.drawable.okou_ic_share) {
                                menu = false
                            },
                        ),
                    close = { menu = false },
                )
            }
        },
        containerColor = MaterialTheme.colorScheme.surface,
        windowInsets = WindowInsets(0),
    )
}

@Composable
private fun CatalogSectionTitle(title: String, top: Boolean = false) {
    OkouSearchSectionTitle(
        title,
        Modifier.padding(
            start = OkouSearchResultDefaults.HorizontalInset,
            top = if (top) OkouSpace.sm else OkouSpace.md,
            bottom = OkouSpace.sm,
        ),
    )
}

@Composable
private fun CatalogResultsSample() {
    Column(Modifier.padding(vertical = OkouSpace.sm)) {
        CatalogSectionTitle("Chats", top = true)
        val chats = CatalogSampleChats.take(2)
        for (title in chats) {
            OkouSearchResultRow(
                onClick = {},
                separator = title != chats.last(),
                leading = { OkouSearchResultDefaults.Icon(UiR.drawable.okou_ic_chat) },
            ) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        CatalogSectionTitle("Messages")
        OkouSearchResultRow(
            onClick = {},
            separator = false,
            leading = { OkouSearchResultDefaults.Icon(UiR.drawable.okou_ic_chat) },
            supporting = {
                OkouSearchResultSupporting(
                    snippet = {
                        Text(
                            "…booked the ryokan for the second week of April, near the river.",
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    metadata = "Yesterday · 2 matches",
                )
            },
        ) {
            Text("Trip to Kyoto", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        CatalogSectionTitle("Workflows")
        OkouSearchResultRow(
            onClick = {},
            separator = false,
            leading = { OkouSearchResultDefaults.Icon(UiR.drawable.okou_ic_account_tree) },
            supporting = { OkouSearchResultSupporting(null, "Every Monday at 9:00") },
        ) {
            Text("Weekly sync notes", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CatalogSearchSheet(onDismiss: () -> Unit) {
    val query = rememberTextFieldState()
    var filter by rememberSaveable { mutableStateOf("All") }
    val sheetState =
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
    val close = {
        query.clearText()
        onDismiss()
    }
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheetState,
        shape = OkouSheetDefaults.shape,
        containerColor = MaterialTheme.colorScheme.background,
        dragHandle = { OkouSheetDragHandle() },
    ) {
        val keyword = query.text.toString().lowercase()
        val matches = CatalogSampleChats.filter {
            keyword.isEmpty() || it.lowercase().contains(keyword)
        }
        Column(Modifier.fillMaxHeight()) {
            Row(
                Modifier.padding(start = OkouSpace.lg, end = OkouSpace.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CatalogSearchField(query, "Search", Modifier.weight(1f))
                OkouCloseButton(close)
            }
            WorkspaceFilterRow(
                options = listOf("All", "Chats", "Messages"),
                selected = filter,
                role = Role.RadioButton,
                label = { it },
                modifier = Modifier.padding(vertical = OkouSpace.sm),
                contentPadding = PaddingValues(horizontal = OkouSpace.lg),
                onSelect = { filter = it },
            )
            if (matches.isEmpty()) {
                OkouEmptyState(
                    "No results",
                    UiR.drawable.okou_ic_search,
                    modifier = Modifier.weight(1f).imePadding(),
                    description = "Try another search.",
                )
            } else {
                LazyColumn(Modifier.weight(1f)) {
                    items(matches, key = { it }) { title ->
                        OkouSearchResultRow(
                            onClick = {},
                            separator = title != matches.last(),
                            leading = {
                                OkouSearchResultDefaults.Icon(UiR.drawable.okou_ic_chat)
                            },
                        ) {
                            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** The search capsule around a native single-line field, the prompt in placeholder grey. */
@Composable
private fun CatalogSearchField(state: TextFieldState, prompt: String, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    OkouSearchBar(modifier) {
        BasicTextField(
            state,
            Modifier.weight(1f),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = SolidColor(colors.primary),
            decorator =
                TextFieldDecorator { field ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (state.text.isEmpty()) {
                            Text(
                                prompt,
                                color = OkouSearchBarDefaults.placeholderColor,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                            )
                        }
                        field()
                    }
                },
        )
    }
}

/** iOS `OkouCatalogSamples.chats`. */
private val CatalogSampleChats =
    listOf(
        "Trip to Kyoto",
        "Quarterly report",
        "Launch checklist",
        "Brand colours",
        "Weekly sync notes",
    )
