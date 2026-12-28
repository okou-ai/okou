package ai.okou.android.artifacts

import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.TestScope

internal fun withPreviewCatalog(
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    block: suspend TestScope.(ArtifactsTestApi, ArtifactCatalogModel) -> Unit,
) =
    withArtifactCatalogModel(unavailableThreads = unavailableThreads) { api, model, _ ->
        model.setActive(true, showCatalog = false)
        block(api, model)
    }

internal fun ArtifactsTestApi.installFiles(
    setup: ArtifactFileRoutes.() -> Unit,
): ArtifactFileRoutes {
    val files = ArtifactFileRoutes(server, TEST_CHAT_PERSONAL).apply(setup)
    commandResponse = files::resolve
    return files
}

internal suspend inline fun <reified T : ArtifactContent> ArtifactCatalogModel.awaitContent(
    id: String,
    clear: Boolean = false,
) = checkNotNull(observePreview(id).first { it?.content is T && (!clear || it.problem == null) })

internal suspend fun ArtifactCatalogModel.awaitProblem(id: String, problem: ArtifactProblem) =
    checkNotNull(observePreview(id).first { it?.problem == problem })
