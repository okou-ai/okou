package ai.okou.android.artifacts

import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.LocalSystemTimeFormatRevision
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w360dp-h800dp")
internal class ArtifactCatalogListTest : ArtifactPreviewFixture() {
    private val first = ArtifactItem("a", "Draft", ArtifactKind.File, 2_000L)
    private val second = ArtifactItem("b", "Report", ArtifactKind.File, 1_000L)
    private val added = ArtifactItem("c", "Summary", ArtifactKind.File, 3_000L)
    private var rows by mutableStateOf(listOf(first, second))
    private var nextCursor by mutableStateOf<String?>(null)
    private var reading by mutableStateOf<ArtifactCatalogRead?>(null)
    private var failure by mutableStateOf<ArtifactCatalogFailure?>(null)
    private var composing by mutableStateOf(false)
    private var owner by mutableStateOf<ArtifactCatalogModel?>(null)
    private var opened: ArtifactPreviewVisit? = null

    private val calendarRevision = mutableIntStateOf(0)

    private fun showCatalog(query: ArtifactQuery = ArtifactQuery()) = setThemedContent {
        CompositionLocalProvider(LocalSystemTimeFormatRevision provides calendarRevision) {
            ArtifactCatalogBody(
                model = owner,
                state =
                    ArtifactCatalogState(
                        query = query,
                        catalog = ConfirmedArtifactCatalog(ArtifactPage(rows, nextCursor), 1L),
                        reading = reading,
                        failedRead = failure,
                    ),
                refreshSnackbar = remember { SnackbarHostState() },
                query = query,
                hasPendingInput = composing,
                onFilter = {},
                onClearQuery = {},
                position = rememberLazyListState(),
                selectedId = null,
                returnFocus = remember { DirectoryReturnFocus() },
                fallbackFocus = remember { FocusRequester() },
                filterFocus = remember { FocusRequester() },
                onSelect = { _, visit -> opened = visit },
            )
        }
    }

    @Test
    fun favoriteDaysFollowLocalMidnightAndUpdatesToTheSavedTime() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Havana"))
            // The clocks jump from 23:59 to 01:00, skipping midnight.
            val after = Instant.parse("2024-03-10T05:00:00Z").toEpochMilli()
            val saved = first.copy(favoritedAt = after)
            rows = listOf(saved)
            showCatalog(ArtifactQuery(ArtifactFilter.Favorites))
            val headers =
                compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            headers.assertCountEquals(1)
            updateAndSettle { rows = rows + second.copy(favoritedAt = after - 1) }
            headers.assertCountEquals(2)
            updateAndSettle {
                TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
                calendarRevision.intValue++
            }
            headers.assertCountEquals(1)
            updateAndSettle { rows = listOf(saved, second.copy(favoritedAt = 1_000L)) }
            headers.assertCountEquals(2)
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun composingKeepsOnlyCommittedRowsAndOpensTheUpdatedArtifact() {
        showCatalog()
        text(first.title).assertIsDisplayed()
        val edited = second.copy(title = "Final report")
        updateAndSettle {
            composing = true
            rows = listOf(first, edited, added.copy(createdAt = 500L))
        }
        text(edited.title).assertIsDisplayed()
        text(added.title).assertDoesNotExist()
        updateAndSettle { rows = listOf(added, edited, first) }
        text(edited.title).performClick()
        compose.runOnIdle {
            val visit = checkNotNull(opened)
            assertEquals(listOf(first, edited), visit.entries.map { it.item })
            assertEquals(edited.id, visit.initialLink)
        }
        updateAndSettle { rows = listOf(edited) }
        text(first.title).assertDoesNotExist()
        text(edited.title).assertIsDisplayed().performClick()
        compose.runOnIdle {
            val visit = checkNotNull(opened)
            assertEquals(edited.id, visit.initialLink)
            assertEquals(edited, visit.entries.single().item)
        }
    }

    @Test
    fun switchingOwnersDuringCompositionShowsOnlyTheNewCatalog(): Unit =
        ArtifactsTestApi().use { api ->
            val models = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer { ArtifactCatalogModel(api.artifacts) { throw it } }
                    },
                )
            }
            compose.runOnUiThread { owner = models["a", ArtifactCatalogModel::class.java] }
            showCatalog()
            text(first.title).assertIsDisplayed()
            updateAndSettle {
                composing = true
                owner = models["b", ArtifactCatalogModel::class.java]
                rows = listOf(added)
            }
            text(first.title).assertDoesNotExist()
            text(added.title).assertIsDisplayed()
            updateAndSettle {
                owner = models["a", ArtifactCatalogModel::class.java]
                rows = listOf(second)
            }
            text(added.title).assertDoesNotExist()
            text(second.title).assertIsDisplayed()
        }

    @Test
    fun composingClearsTheFailedTailWhenRefreshConfirmsAnEmptyCatalog() {
        nextCursor = "owned:2"
        failure = ArtifactCatalogFailure.More
        showCatalog()
        text("Couldn’t load more").assertIsDisplayed()
        updateAndSettle {
            composing = true
            rows = emptyList()
            nextCursor = null
            failure = null
        }
        text("No artifacts yet").assertIsDisplayed()
        text("Couldn’t load more").assertDoesNotExist()
        tag("artifact_row_skeleton").assertDoesNotExist()
    }

    @Test
    fun losingEveryHeldRowDoesNotAnnounceAnEmptyCatalogWithNewResults() {
        nextCursor = "owned:2"
        reading = ArtifactCatalogRead.More
        showCatalog()
        text(second.title).assertIsDisplayed()
        tag("artifact_row_skeleton").assertIsDisplayed()
        updateAndSettle {
            composing = true
            rows = listOf(added)
            nextCursor = null
            reading = null
        }
        tag("artifact_row_skeleton").assertDoesNotExist()
        text(first.title).assertDoesNotExist()
        text(second.title).assertDoesNotExist()
        text(added.title).assertDoesNotExist()
        text("No artifacts yet").assertDoesNotExist()
        updateAndSettle { composing = false }
        text(added.title).assertIsDisplayed()
        updateAndSettle {
            composing = true
            rows = emptyList()
        }
        text("No artifacts yet").assertIsDisplayed()
    }
}
