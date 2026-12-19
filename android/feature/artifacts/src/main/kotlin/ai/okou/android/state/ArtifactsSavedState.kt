package ai.okou.android.state

import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.isInMemoryOnlyArtifactLink
import ai.okou.android.artifacts.previewMode
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue

private fun String?.restorableArtifactId(): String? =
    this?.takeIf { it.isNotEmpty() && !it.isInMemoryOnlyArtifactLink() }

@Composable
fun rememberLocalFileSaveTarget(): MutableState<String?> =
    rememberSaveable(
        stateSaver =
            Saver<String?, String>(
                save = { target -> target.restorableArtifactId() },
                restore = { saved -> saved.restorableArtifactId() },
            ),
    ) {
        mutableStateOf(null)
    }

fun restoreArtifactPreviewMode(
    raw: Any?,
    isImage: Any?,
    isVideo: Any?,
    isPdf: Any?,
    isPresentation: Any?,
): ArtifactPreviewMode =
    ArtifactPreviewMode.entries.firstOrNull { it.name == raw }
        ?: when {
            isImage == true -> ArtifactPreviewMode.Image
            isVideo == true -> ArtifactPreviewMode.Video
            isPdf == true -> ArtifactPreviewMode.Pdf
            isPresentation == true -> ArtifactPreviewMode.Presentation
            else -> ArtifactPreviewMode.Standard
        }

data class ArtifactCatalogOpening(
    val query: ArtifactQuery,
    val mode: ArtifactPreviewMode = ArtifactPreviewMode.Standard,
)

class ArtifactPageState(
    filter: ArtifactFilter = ArtifactFilter.All,
    selectedId: String? = null,
    restoreSourceArtifactId: String? = null,
    pickerArtifactId: String? = null,
    openingRow: DirectoryOpeningRow? = null,
    catalogOpening: ArtifactCatalogOpening? = null,
) {
    var filter by mutableStateOf(filter)
    var selectedId by mutableStateOf(selectedId)
    var restoreSourceArtifactId by mutableStateOf(restoreSourceArtifactId)
    var pickerArtifactId by mutableStateOf(pickerArtifactId)
    var openingRow by mutableStateOf(openingRow)
    var catalogOpening by mutableStateOf(catalogOpening)

    fun reset() {
        filter = ArtifactFilter.All
        selectedId = null
        restoreSourceArtifactId = null
        pickerArtifactId = null
        openingRow = null
        catalogOpening = null
    }
}

@Composable
fun rememberArtifactPageState(
    initialSelectedId: String? = null,
    resolvedPreviewKind: (String) -> ArtifactKind? = { null },
): ArtifactPageState =
    rememberSaveable(
        saver =
            Saver<ArtifactPageState, Map<*, *>>(
                save = { page ->
                    val opening = page.catalogOpening
                    val withinQueryBudget =
                        opening == null ||
                            opening.query.keyword.length <= MAX_SAVED_SEARCH_QUERY_CHARS
                    val savedOpeningRow = page.openingRow.takeIf { withinQueryBudget }
                    val selectedId = page.selectedId.restorableArtifactId()
                    val resolvedKind = selectedId?.let(resolvedPreviewKind)
                    val openingMode = opening?.let { resolvedKind?.previewMode() ?: it.mode }
                    savedRecord(
                        "filter" to page.filter.name,
                        "selectedId" to selectedId,
                        "sourceArtifactId" to page.restoreSourceArtifactId.restorableArtifactId(),
                        "pickerArtifactId" to page.pickerArtifactId.restorableArtifactId(),
                        "openingIndex" to savedOpeningRow?.index,
                        "openingFilter" to opening?.query?.filter?.name,
                        "openingKeyword" to opening?.query?.keyword?.takeIf { withinQueryBudget },
                        "openingMode" to openingMode?.name,
                        "openingOffset" to savedOpeningRow?.offset,
                    )
                },
                restore = { fields ->
                    val openingFilter =
                        ArtifactFilter.entries.firstOrNull {
                            it.name == fields["openingFilter"]
                        }
                    ArtifactPageState(
                        ArtifactFilter.entries.firstOrNull { it.name == fields["filter"] }
                            ?: ArtifactFilter.All,
                        (fields["selectedId"] as? String).restorableArtifactId(),
                        (fields["sourceArtifactId"] as? String).restorableArtifactId(),
                        (fields["pickerArtifactId"] as? String).restorableArtifactId(),
                        openingRow =
                            (fields["openingIndex"] as Int?)?.let { index ->
                                DirectoryOpeningRow(index, fields["openingOffset"] as Int?)
                            },
                        catalogOpening =
                            openingFilter?.let {
                                ArtifactCatalogOpening(
                                    ArtifactQuery(
                                        it,
                                        (fields["openingKeyword"] as? String)
                                            ?.takeIf { keyword ->
                                                keyword.length <= MAX_SAVED_SEARCH_QUERY_CHARS
                                            }
                                            .orEmpty(),
                                    ),
                                    restoreArtifactPreviewMode(
                                        raw = fields["openingMode"],
                                        isImage = fields["openingImage"],
                                        isVideo = fields["openingVideo"],
                                        isPdf = fields["openingPdf"],
                                        isPresentation = fields["openingPresentation"],
                                    ),
                                )
                            },
                    )
                },
            ),
    ) {
        ArtifactPageState(selectedId = initialSelectedId)
    }

@Composable fun rememberArtifactPageHolder(): SaveableStateHolder = rememberSaveableStateHolder()

class ArtifactPreviewPageHistory {
    private var pages: SaveableStateHolder? = null

    @Composable
    fun Content(content: @Composable (SaveableStateHolder) -> Unit) {
        val parentRegistry = LocalSaveableStateRegistry.current
        // The visit retains reading positions in memory. The Activity saves its own UI metadata.
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            val holder = pages ?: rememberSaveableStateHolder()
            SideEffect { pages = holder }
            CompositionLocalProvider(LocalSaveableStateRegistry provides parentRegistry) {
                content(holder)
            }
        }
    }
}
