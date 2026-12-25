package ai.okou.android

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.*

/** The real composer session reaches the canonical catalog, recency, and chat endpoints. */
internal class ComposerWorkflowApiFixture(composer: ComposerApiFixture) {
    val recentWrites = CopyOnWriteArrayList<List<String>>()
    val catalogReads = CopyOnWriteArrayList<Unit>()
    @Volatile var beforeCatalog: () -> Unit = {}
    @Volatile var beforeRecent: () -> Unit = {}
    @Volatile var catalogStatus = 200
    @Volatile var recent = listOf(ReviewId, ReleaseId)

    init {
        composer.chats.interceptCommand { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/workflows/for-composer" -> {
                    catalogReads += Unit
                    beforeCatalog()
                    if (catalogStatus == 200) Catalog.toJsonResponse()
                    else errorResponse("FORBIDDEN", "Catalog unavailable", catalogStatus)
                }
                "/api/workflows/recent" -> {
                    beforeRecent()
                    """{"workflowIds":${Json.encodeToString(recent)}}""".toJsonResponse()
                }
                "/api/workflows/recent/use" -> {
                    val ids =
                        request.jsonBody().getValue("workflowIds").jsonArray.map {
                            it.jsonPrimitive.content
                        }
                    recentWrites += ids
                    recent = (ids + recent).distinct()
                    """{"workflowIds":${Json.encodeToString(recent)}}""".toJsonResponse()
                }
                else -> null
            }
        }
    }

    companion object {
        const val ReleaseId = "94275ba7-29a4-41c4-8248-b623171b1300"
        const val ReviewId = "94275ba7-29a4-41c4-8248-b623171b1301"
        private val Catalog =
            """
            [
              {"id":"$ReleaseId","name":"release-check","displayName":"Release check","description":"Verify the release checklist"},
              {"id":"$ReviewId","name":"review-changes","displayName":"Review changes","description":"Review the current changes"},
              {"id":"94275ba7-29a4-41c4-8248-b623171b1302","name":"daily-digest","displayName":"Daily digest","description":"Summarize workspace activity"},
              {"id":"94275ba7-29a4-41c4-8248-b623171b1303","name":"release-notes","displayName":"Release notes","description":"Draft a release summary"},
              {"id":"94275ba7-29a4-41c4-8248-b623171b1304","name":"weekly-plan","displayName":"Weekly plan","description":null}
            ]
        """
                .trimIndent()
    }
}
