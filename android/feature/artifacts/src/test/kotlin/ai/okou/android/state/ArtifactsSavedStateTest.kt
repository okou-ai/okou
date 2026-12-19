package ai.okou.android.state

import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactsTestApplication
import ai.okou.android.artifacts.ExternalImagePreviewPrefix
import ai.okou.android.artifacts.MAX_SAVED_ARTIFACT_LINK_CHARS
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactsSavedStateTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun artifactPageStateRoundTripsFieldsAndResolvesOpeningPreviewMode() {
        val restoration = StateRestorationTester(compose)
        lateinit var page: ArtifactPageState
        restoration.setContent {
            page =
                rememberArtifactPageState(
                    resolvedPreviewKind = { id -> if (id == "pdf-1") ArtifactKind.Pdf else null },
                )
        }
        compose.runOnIdle {
            page.filter = ArtifactFilter.Files
            page.selectedId = "pdf-1"
            page.restoreSourceArtifactId = "src-1"
            page.pickerArtifactId = "pick-1"
            page.openingRow = DirectoryOpeningRow(index = 4, offset = 32)
            page.catalogOpening =
                ArtifactCatalogOpening(
                    query = ArtifactQuery(ArtifactFilter.Files, "quarterly"),
                    mode = ArtifactPreviewMode.Standard,
                )
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(ArtifactFilter.Files, page.filter)
            assertEquals("pdf-1", page.selectedId)
            assertEquals("src-1", page.restoreSourceArtifactId)
            assertEquals("pick-1", page.pickerArtifactId)
            assertEquals(DirectoryOpeningRow(index = 4, offset = 32), page.openingRow)
            assertEquals(
                ArtifactCatalogOpening(
                    query = ArtifactQuery(ArtifactFilter.Files, "quarterly"),
                    mode = ArtifactPreviewMode.Pdf,
                ),
                page.catalogOpening,
            )
        }
    }

    @Test
    fun artifactPageStateDropsOversizedSearchKeywordAndOpeningRowOnSave() {
        val restoration = StateRestorationTester(compose)
        lateinit var page: ArtifactPageState
        restoration.setContent { page = rememberArtifactPageState() }
        compose.runOnIdle {
            page.openingRow = DirectoryOpeningRow(index = 7, offset = 12)
            page.catalogOpening =
                ArtifactCatalogOpening(
                    query =
                        ArtifactQuery(
                            ArtifactFilter.All,
                            "a".repeat(MAX_SAVED_SEARCH_QUERY_CHARS + 1),
                        ),
                    mode = ArtifactPreviewMode.Image,
                )
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertNull(page.openingRow)
            assertEquals(
                ArtifactCatalogOpening(
                    query = ArtifactQuery(ArtifactFilter.All, ""),
                    mode = ArtifactPreviewMode.Image,
                ),
                page.catalogOpening,
            )
        }
    }

    @Test
    fun artifactPageStateDropsInMemoryOnlyArtifactLinksAndOversizedIds() {
        val restoration = StateRestorationTester(compose)
        lateinit var page: ArtifactPageState
        restoration.setContent { page = rememberArtifactPageState() }
        compose.runOnIdle {
            page.selectedId = "${ExternalImagePreviewPrefix}https://cdn.example/secret.png"
            page.restoreSourceArtifactId = "https://pv-capability-slug.okou.app/"
            page.pickerArtifactId = "a".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS + 1)
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertNull(page.selectedId)
            assertNull(page.restoreSourceArtifactId)
            assertNull(page.pickerArtifactId)
        }
    }

    @Test
    fun restoreArtifactPreviewModeSupportsExplicitNameAndLegacyFlags() {
        assertEquals(
            ArtifactPreviewMode.Presentation,
            restoreArtifactPreviewMode("Presentation", null, null, null, null),
        )
        assertEquals(
            ArtifactPreviewMode.Image,
            restoreArtifactPreviewMode(null, isImage = true, null, null, null),
        )
        assertEquals(
            ArtifactPreviewMode.Video,
            restoreArtifactPreviewMode(null, null, isVideo = true, null, null),
        )
        assertEquals(
            ArtifactPreviewMode.Pdf,
            restoreArtifactPreviewMode(null, null, null, isPdf = true, null),
        )
        assertEquals(
            ArtifactPreviewMode.Presentation,
            restoreArtifactPreviewMode(null, null, null, null, isPresentation = true),
        )
        assertEquals(
            ArtifactPreviewMode.Standard,
            restoreArtifactPreviewMode("Unknown", null, null, null, null),
        )
    }

    @Test
    fun previewPageHistoryRetainsInMemoryStateWithoutLeakingToParentRegistry() {
        val history = ArtifactPreviewPageHistory()
        val parentRegistry = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
        var activePage by mutableStateOf("first")
        var firstValue = -1
        var secondValue = -1

        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides parentRegistry) {
                history.Content { holder ->
                    holder.SaveableStateProvider(activePage) {
                        var count by rememberSaveable { mutableIntStateOf(0) }
                        if (activePage == "first") {
                            if (count == 0) count = 42
                            firstValue = count
                        } else {
                            if (count == 0) count = 99
                            secondValue = count
                        }
                    }
                }
            }
        }

        compose.runOnIdle {
            assertEquals(42, firstValue)
            activePage = "second"
        }
        compose.runOnIdle {
            assertEquals(99, secondValue)
            activePage = "first"
        }
        compose.runOnIdle {
            assertEquals(42, firstValue)
            assertEquals(emptyMap<String, List<Any?>>(), parentRegistry.performSave())
        }
    }
}
