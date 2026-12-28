package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.core.view.children
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.annotation.*

internal const val REFRESH_FAILURE = "Couldn’t refresh. Showing the last loaded artifacts."

internal const val EMPTY_ITEMS_JSON = """{"items":[]}"""

internal val ArtifactCatalogRootTestFixture.realtime
    get() = app.realtimeService as TestRealtimeService

internal fun ArtifactCatalogRootTestFixture.row(title: String) =
    hasText(title) and hasTestTag("artifact_row")

internal fun ArtifactCatalogRootTestFixture.actionsFor(title: String) {
    val button = hasContentDescription("Artifact actions") and hasAnyAncestor(row(title))
    awaitMatch(button).performClick()
}

internal fun ArtifactCatalogRootTestFixture.backToArtifacts() =
    desc("Back to artifacts").performClick()

internal fun ArtifactCatalogRootTestFixture.backToPreview() =
    desc("Back to artifact preview").performClick()

internal fun ArtifactCatalogRootTestFixture.search(keyword: String) =
    tag("chat_search_query").apply { performTextReplacement(keyword) }

internal fun ArtifactCatalogRootTestFixture.openWorkspaceSearch(keyword: String) =
    tag("workspace_search_entry").performClick().let { search(keyword) }

internal fun ArtifactCatalogRootTestFixture.surfaceBounds() =
    tag("artifact_preview_surface").bounds()

internal fun ArtifactCatalogRootTestFixture.hasSkeletons() =
    hasAny(hasTestTag("artifact_row_skeleton"))

internal val DpRect.cx
    get() = (left.value + right.value) / 2f

internal fun SemanticsNodeInteraction.scrollBy(dy: Float) =
    performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, dy)) }

internal fun SemanticsNodeInteraction.customActions() =
    fetchSemanticsNode().config[SemanticsActions.CustomActions]

internal fun SemanticsNodeInteraction.assertCatalogTypography(
    fontSize: TextUnit,
    fontWeight: FontWeight? = null,
): TextLayoutResult =
    assertTypography(
        fontSize,
        lineHeight = okouStyle(FontFamily.Default, fontSize.value.toInt()).lineHeight,
        fontWeight = fontWeight,
    )

internal fun hasCustomAction(label: String) =
    SemanticsMatcher("has $label") { node ->
        node.config.contains(SemanticsActions.CustomActions) &&
            node.config[SemanticsActions.CustomActions].any { it.label == label }
    }

internal fun ArtifactCatalogRootTestFixture.catalogItems(query: ArtifactQuery = ArtifactQuery()) =
    artifactModel.observeCatalog(query).value.page?.items

internal fun ArtifactCatalogRootTestFixture.awaitRemovedFromCatalog(
    id: String,
    query: ArtifactQuery = ArtifactQuery(),
) =
    waitMainIdle("refreshed catalog omits the original row") {
        catalogItems(query)?.none { it.id == id } == true
    }

internal fun ArtifactCatalogRootTestFixture.manualClock(
    vararg latches: CountDownLatch,
    block: () -> Unit,
) = releaseLatches(*latches) { compose.runWithManualClock(block) }

internal fun <T> ArtifactCatalogRootTestFixture.manualClockResult(
    vararg latches: CountDownLatch,
    block: () -> T,
): T = releaseLatchesResult(*latches) { compose.runWithManualClockResult(block) }

internal fun ArtifactCatalogRootTestFixture.interceptChatRelations(
    children: () -> MockResponse = { EMPTY_ITEMS_JSON.toJsonResponse() },
    communications: () -> MockResponse = { EMPTY_ITEMS_JSON.toJsonResponse() },
) = interceptCommands { request, respond ->
    when (request.requestUrl?.encodedPath) {
        "/api/chat-threads/$CHAT_PERSONAL/relations/children" -> children()
        "/api/chat-threads/$CHAT_PERSONAL/relations/communications" -> communications()
        else -> respond(request)
    }
}

internal fun ArtifactCatalogRootTestFixture.installSecondChat(
    sourceTitle: String,
    secondTitle: String,
) {
    val previous = app.fixture.events
    app.fixture.events = { request ->
        if (request.requestUrl?.queryParameter("sinceSeqId") != null) previous(request)
        else {
            val second =
                chatEventWire(
                    "77777777-7777-4777-8777-777777777777",
                    23,
                    CHAT_IN_PROJECT,
                    title = secondTitle,
                )
            """{"events":[${chatEventWire(title = sourceTitle)},$second],"hasMore":false}"""
                .toJsonResponse()
        }
    }
}

internal fun ArtifactCatalogRootTestFixture.installFixture(
    block: ArtifactApiFixture.() -> Unit = {},
) =
    ArtifactApiFixture(app.fixture).apply {
        install()
        block()
    }

internal fun ArtifactCatalogRootTestFixture.startOnList() {
    app.responseGate.countDown()
    waitIdle {
        val state =
            compose.activity.sessionModel().uiState.value.ready?.chats?.uiState?.value
                ?: return@waitIdle false
        state.confirmedAt != null &&
            state.projectsPhase == ChatReadPhase.Ready &&
            state.indicatorsPhase == ChatReadPhase.Ready
    }
    awaitText("Research")
    awaitText("Personal chat")
}

internal fun ArtifactCatalogRootTestFixture.startChat(
    fixture: ArtifactApiFixture = installFixture(),
    awaitItem: String? = null,
): ArtifactApiFixture {
    app.responseGate.countDown()
    clickAfter(fixture.sourceTitle)
    if (awaitItem != null) awaitText(awaitItem)
    return fixture
}

internal enum class CatalogStart {
    LIST,
    HUB,
    RESOURCES,
    CHAT,
}

internal fun ArtifactCatalogRootTestFixture.installAndOpen(
    start: CatalogStart = CatalogStart.LIST,
    fixture: ArtifactApiFixture? = null,
    filter: String? = null,
    extraFiles: Int = 0,
    includeVideo: Boolean = false,
    awaitItem: ((ArtifactApiFixture) -> String)? = null,
    clickItem: ((ArtifactApiFixture) -> String)? = null,
    setup: ArtifactApiFixture.() -> Unit = {},
): ArtifactApiFixture {
    val api =
        fixture
            ?: ArtifactApiFixture(app.fixture, includeVideo = includeVideo, extraFiles = extraFiles)
    api.install()
    api.setup()
    if (start == HUB) openFilteredItem(api, filter)
    else {
        app.responseGate.signalAndAwait { awaitText(api.sourceTitle) }
        if (start == RESOURCES) {
            text(api.sourceTitle).performClick()
            openChatAction("Chat resources")
        } else if (start == CHAT) text(api.sourceTitle).performClick()
    }
    awaitItem?.invoke(api)?.let { awaitText(it) }
    clickItem?.invoke(api)?.let { clickAfter(it) }
    return api
}
