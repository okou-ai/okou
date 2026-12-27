package ai.okou.android.settings

import ai.okou.android.CommittedSearchInput
import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFailure
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.PreserveReturnRowPosition
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsRowPlaceholder
import ai.okou.android.SettingsSection
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.feature.settings.R
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.searchClearAction
import ai.okou.android.state.rememberDirectoryReturnFocus
import ai.okou.android.state.rememberLicenseSearchInput
import ai.okou.android.state.rememberSavedKey
import ai.okou.android.topScrollEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Stable
class OpenSourceLicensesVisit(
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
fun rememberOpenSourceLicensesVisit(): OpenSourceLicensesVisit {
    val assets = LocalContext.current.applicationContext.assets
    val resultState =
        remember(assets) {
            mutableStateOf(PackagedOpenSourceLicenses.cached?.let { Result.success(it) })
        }
    LaunchedWhenInteractive(assets) {
        if (resultState.value == null) resultState.value = PackagedOpenSourceLicenses.read(assets)
    }
    val selected = rememberSavedKey()
    val search = rememberLicenseSearchInput()
    val position = rememberLazyListState()
    val returnFocus = rememberDirectoryReturnFocus()
    return remember(selected, resultState, search, position, returnFocus) {
        OpenSourceLicensesVisit(selected, resultState, search, position, returnFocus)
    }
}

@Composable
fun OpenSourceLicensesReadStatus(failed: Boolean) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val frame = Modifier.widthIn(max = 720.dp).fillMaxWidth()
        if (failed) {
            ContentReadFailure(
                R.string.settings_licenses_unavailable,
                frame.fillMaxSize().pageBottomInset(),
            )
        } else {
            val visible = rememberPreparationSkeleton(preparing = true)
            Box(frame.padding(16.dp)) { SettingsPlaceholder(visible = visible) }
        }
    }
}

@Composable
fun OpenSourceLicensesList(visit: OpenSourceLicensesVisit, open: () -> Unit) {
    val catalog = visit.catalog
    Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.TopCenter) {
        val search = visit.search
        val query = search.committedText.trim()
        val entries =
            remember(catalog, query) {
                val all = catalog?.entries.orEmpty()
                if (query.isEmpty()) all else all.filter { it.matches(query) }
            }
        val searchFocus = remember { FocusRequester() }
        val rowFocus = remember { FocusRequester() }
        val returnRow =
            visit.returnFocus.pending?.let { request ->
                entries
                    .indexOfFirst { it.id == request.rowKey }
                    .takeIf { it >= 0 }
                    ?.let { index -> DirectoryReturnFocus.RowPosition(request.rowKey, index) }
            }
        ObserveCommittedSearchInput(search.state, search::onComposingChange) {
            if (search.commit(it)) visit.position.requestScrollToItem(0)
        }
        val restore =
            Modifier.restoreDirectoryFocus(
                visit.returnFocus,
                ready = catalog != null,
                visit.position,
                rowFocus,
                searchFocus,
                rowEnabled = returnRow != null,
                revealRow = returnRow,
            )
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
                enabled = catalog != null,
            )
            if (catalog == null) {
                if (visit.result?.isFailure == true) OpenSourceLicensesReadStatus(failed = true)
                else if (rememberPreparationSkeleton(preparing = true)) {
                    Column(Modifier.padding(horizontal = OkouControl.pageInset)) {
                        SettingsGroup {
                            repeat(4) { index ->
                                if (index > 0)
                                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
                                SettingsRowPlaceholder {
                                    OkouSkeletonBlock(Modifier.size(OkouIconSize.inline))
                                }
                            }
                        }
                    }
                }
                return@Column
            }
            val bottomInset = rememberPageBottomInset()
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).then(bottomInset.modifier)) {
                val viewport = maxHeight - bottomInset.height
                LazyColumn(
                    modifier =
                        Modifier.fillMaxSize()
                            .topScrollEdge(
                                LocalOkouColors.current.groupedBackground,
                                visit.position,
                            ),
                    state = visit.position,
                    contentPadding = bottomInset.contentPadding(bottom = 24.dp),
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
                            index,
                            entries.size,
                            modifier =
                                if (entry.id == returnRow?.key)
                                    Modifier.focusRequester(rowFocus)
                                        .then(PreserveReturnRowPosition)
                                else Modifier,
                        ) {
                            search.cancelComposition()
                            visit.returnFocus.returningFrom(entry.id)
                            visit.select(entry.id)
                            open()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenSourceLicenseRow(
    entry: OpenSourceLicenseEntry,
    index: Int,
    count: Int,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val licenses = entry.licenseNames.joinToString(", ")
    val supporting =
        entry.version?.let { stringResource(UiR.string.okou_metadata, it, licenses) } ?: licenses
    OkouGroupedItem(index, count, Modifier.padding(horizontal = OkouControl.pageInset)) {
        SettingsRow(
            entry.name,
            leading = null,
            modifier = modifier,
            supportingText = supporting,
            onClick = onClick,
        )
    }
}

@Composable
fun OpenSourceLicenseDetail(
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
                valueFontFamily = OkouMonoFontFamily,
            )
        }
        entry.projectUrl?.let { url ->
            SettingsDivider(startInset = OkouListDefaults.DividerInset)
            SettingsRow(
                stringResource(R.string.settings_license_website),
                leading = null,
                onClick = settingsWebClick(url, snackbar),
                trailingIcon = UiR.drawable.okou_ic_open_in_new,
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
