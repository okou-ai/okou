package ai.okou.android.settings

import ai.okou.android.CommittedSearchInput
import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFailure
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.LocalWorkspacePaneInteractive
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.PreserveReturnRowPosition
import ai.okou.android.R
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.searchClearAction
import ai.okou.android.state.rememberDirectoryReturnFocus
import ai.okou.android.state.rememberLicenseDetailId
import ai.okou.android.state.rememberLicenseSearchInput
import ai.okou.android.workspaceSearchFocusOutline
import ai.okou.android.workspaceSegmentedListItemColors
import ai.okou.android.workspaceSegmentedRowPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Stable
internal class OpenSourceLicensesVisit(
    private val selected: MutableState<String?>,
    private val resultState: State<Result<OpenSourceLicenseCatalog>?>,
    val search: CommittedSearchInput,
    val position: LazyListState,
    val returnFocus: DirectoryReturnFocus,
) {
    val result
        get() = resultState.value

    val catalog
        get() = result?.getOrNull()

    val detail
        get() = catalog?.entries?.firstOrNull { it.id == selected.value }

    fun select(id: String) {
        selected.value = id
    }
}

@Composable
internal fun rememberOpenSourceLicensesVisit(): OpenSourceLicensesVisit {
    val assets = LocalContext.current.applicationContext.assets
    val resultState =
        produceState(PackagedOpenSourceLicenses.cached?.let { Result.success(it) }, assets) {
            if (value == null) value = PackagedOpenSourceLicenses.read(assets)
        }
    val selected = rememberLicenseDetailId()
    val search = rememberLicenseSearchInput()
    val position = rememberLazyListState()
    val returnFocus = rememberDirectoryReturnFocus()
    return remember(selected, resultState, search, position, returnFocus) {
        OpenSourceLicensesVisit(selected, resultState, search, position, returnFocus)
    }
}

@Composable
internal fun OpenSourceLicensesReadStatus(failed: Boolean) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val frame = Modifier.widthIn(max = 720.dp).fillMaxWidth()
        if (failed) {
            ContentReadFailure(R.string.settings_licenses_unavailable, frame.fillMaxSize())
        } else {
            val visible = rememberPreparationSkeleton(preparing = true)
            Box(frame.padding(16.dp)) { SettingsPlaceholder(visible = visible) }
        }
    }
}

@Composable
internal fun OpenSourceLicensesList(visit: OpenSourceLicensesVisit, open: () -> Unit) {
    val catalog = visit.catalog
    if (catalog == null) {
        OpenSourceLicensesReadStatus(visit.result?.isFailure == true)
        return
    }
    Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.TopCenter) {
        val search = visit.search
        val query = search.committedText.trim()
        val entries =
            remember(catalog, query) {
                if (query.isEmpty()) catalog.entries
                else catalog.entries.filter { it.matches(query) }
            }
        val searchFocus = remember { FocusRequester() }
        val rowFocus = remember { FocusRequester() }
        val interactive = LocalWorkspacePaneInteractive.current
        val pending = visit.returnFocus.pending.takeIf { interactive }
        val returnRow = pending?.let { request ->
            entries
                .indexOfFirst { it.id == request.rowKey }
                .takeIf { it >= 0 }
                ?.let { index ->
                    DirectoryReturnFocus.RowPosition(request.rowKey, index)
                }
        }
        val inputMode = LocalInputModeManager.current
        val restore =
            if (interactive) {
                ObserveCommittedSearchInput(search.state, search::onComposingChange) {
                    if (search.commit(it)) visit.position.requestScrollToItem(0)
                }
                Modifier.restoreDirectoryFocus(
                    visit.returnFocus,
                    ready = true,
                    visit.position,
                    rowFocus,
                    searchFocus,
                    rowEnabled = returnRow != null,
                    revealRow = returnRow,
                )
            } else Modifier
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxSize().then(restore).padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WorkspaceSearchInput(
                search.state,
                stringResource(R.string.settings_licenses_search),
                onClear =
                    searchClearAction(searchFocus) {
                        if (search.clear()) visit.position.requestScrollToItem(0)
                    },
                modifier = Modifier.padding(horizontal = 16.dp).focusRequester(searchFocus),
            )
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val viewport = maxHeight
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = visit.position,
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    if (entries.isEmpty()) {
                        item {
                            ContentEmpty(
                                R.string.settings_licenses_empty,
                                viewport,
                                Modifier.fillMaxWidth(),
                                horizontalInset = 16.dp,
                            )
                        }
                    }
                    itemsIndexed(entries, key = { _, entry -> entry.id }) { index, entry ->
                        OpenSourceLicenseRow(
                            entry,
                            SegmentedRowPosition(index, entries.size),
                            modifier =
                                if (entry.id == returnRow?.key)
                                    Modifier.focusRequester(rowFocus)
                                        .then(PreserveReturnRowPosition)
                                else Modifier,
                        ) {
                            search.cancelComposition()
                            visit.returnFocus.returningFrom(entry.id, inputMode.inputMode)
                            visit.select(entry.id)
                            open()
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OpenSourceLicenseRow(
    entry: OpenSourceLicenseEntry,
    position: SegmentedRowPosition,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val licenses = entry.licenseNames.joinToString(", ")
    val supporting =
        entry.version?.let { stringResource(R.string.settings_license_version, it, licenses) }
            ?: licenses
    val shapes = ListItemDefaults.segmentedShapes(position.index, position.count)
    SegmentedListItem(
        onClick = onClick,
        shapes = shapes,
        colors = workspaceSegmentedListItemColors(),
        modifier =
            Modifier.fillMaxWidth()
                .workspaceSegmentedRowPadding(position)
                .then(modifier)
                .heightIn(min = 72.dp)
                .workspaceSearchFocusOutline(shapes.focusedShape)
                .semantics { role = Role.Button },
        supportingContent = {
            Text(supporting, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingContent = {
            Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(24.dp))
        },
        content = { Text(entry.name) },
    )
}

@Composable
internal fun OpenSourceLicenseDetail(
    entry: OpenSourceLicenseEntry,
    catalog: OpenSourceLicenseCatalog,
    snackbar: SnackbarHostState,
) {
    SettingsGroup {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsDetailRow(
                stringResource(R.string.settings_license_name),
                entry.licenseNames.joinToString("\n"),
            )
            if (entry.copyright.isNotEmpty()) {
                SettingsDetailRow(
                    stringResource(R.string.settings_license_copyright),
                    entry.copyright.joinToString("\n"),
                )
            }
            val isMaven = entry.coordinates.isNotEmpty()
            SettingsDetailRow(
                stringResource(
                    if (isMaven) R.string.settings_license_artifacts
                    else R.string.settings_license_source,
                ),
                (if (isMaven) entry.coordinates else entry.sources).joinToString("\n"),
                valueFontFamily = FontFamily.Monospace,
            )
        }
        entry.projectUrl?.let { url ->
            HorizontalDivider()
            SettingsRow(
                stringResource(R.string.settings_license_website),
                leading = {},
                onClick = settingsWebClick(url, snackbar),
                trailingIcon = R.drawable.ic_open_in_new,
            )
        }
    }
    if (entry.notices.isNotEmpty()) {
        LicenseTextSection(R.string.settings_license_notices, entry.notices, catalog.texts)
    }
    LicenseTextSection(R.string.settings_license_text, entry.licenses, catalog.texts)
}

@Composable
private fun LicenseTextSection(title: Int, keys: List<String>, texts: Map<String, String>) {
    SettingsSection(stringResource(title)) {
        SettingsGroup {
            SelectionContainer(Modifier.fillMaxWidth().padding(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    for (key in keys) {
                        Text(texts.getValue(key), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
