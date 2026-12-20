package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.artifacts.R
import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h892dp",
    application = ArtifactsTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtifactSqlitePreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun createDatabase(name: String, vararg statements: String): File {
        val file = File(temporary.newFolder(), name)
        BundledSQLiteDriver().open(file.path).use { connection ->
            for (sql in statements) {
                connection.execSQL(sql)
            }
        }
        return file
    }

    private fun clipboard(): String? =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    private fun sampleOverlay(
        file: File,
        schemaObject: SqliteSchemaObject,
        canExport: Boolean = true,
        initiallyExpanded: Boolean = false,
    ): SqliteTableOverlay =
        SqliteTableOverlay(
            openerArtifactId = "artifact-1",
            parentOverlayId = null,
            databaseFile = file,
            schemaObject = schemaObject,
            canExport = canExport,
            initiallyExpanded = initiallyExpanded,
        )

    @Test
    fun overviewRendersSummarySectionsAndDisablesVirtualTables() {
        val opened = mutableListOf<String>()
        val users =
            SqliteSchemaObject(
                name = "users",
                kind = SqliteObjectKind.Table,
                columns = listOf(SqliteColumn("id", "INTEGER", true)),
                rowCount = 1_000,
                rowCountCapped = true,
            )
        val activeUsers =
            SqliteSchemaObject(
                name = "active_users",
                kind = SqliteObjectKind.View,
                columns = listOf(SqliteColumn("id", "INTEGER", false)),
            )
        val docsFts =
            SqliteSchemaObject(
                name = "docs_fts",
                kind = SqliteObjectKind.VirtualTable,
                columns = emptyList(),
            )
        val index =
            SqliteDatabaseIndex(
                fileSizeBytes = 12_288L,
                objects = listOf(users, activeUsers, docsFts),
                truncatedObjects = true,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    ArtifactSqliteOverviewBody(
                        index = index,
                        active = true,
                        onOpenObject = { opened += it.name },
                    )
                }
            }
        }

        compose.onNodeWithTag("artifact_sqlite_summary").assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_truncated_objects").assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_section_tables").assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_section_views").assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_section_unsupported").assertIsDisplayed()
        compose.onNodeWithText("1 column · 1,000+ rows").assertIsDisplayed()
        compose.onNodeWithText("1 column · View").assertIsDisplayed()
        compose.onNodeWithText("Virtual table · Unsupported").assertIsDisplayed()

        compose.onNodeWithTag("artifact_sqlite_object_docs_fts").assertIsNotEnabled()
        compose.onNodeWithTag("artifact_sqlite_object_users").assertIsEnabled().performClick()
        compose
            .onNodeWithTag("artifact_sqlite_object_active_users")
            .assertIsEnabled()
            .performClick()

        assertEquals(listOf("users", "active_users"), opened)
    }

    @Test
    fun tableDetailRendersStickyHeaderNullBlobAndNumbers() {
        val db =
            createDatabase(
                "detail.sqlite",
                "CREATE TABLE items (id INTEGER PRIMARY KEY, score REAL, note TEXT, raw BLOB)",
                "INSERT INTO items VALUES (1, 9.5, 'Alpha', X'01020304')",
                "INSERT INTO items VALUES (2, NULL, 'Beta', NULL)",
            )
        val schemaObject =
            SqliteSchemaObject(
                name = "items",
                kind = SqliteObjectKind.Table,
                columns =
                    listOf(
                        SqliteColumn("id", "INTEGER", true),
                        SqliteColumn("score", "REAL", false),
                        SqliteColumn("note", "TEXT", false),
                        SqliteColumn("raw", "BLOB", false),
                    ),
                rowCount = 2,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay = sampleOverlay(db, schemaObject),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        compose.waitUntil(5_000) {
            runCatching {
                    compose.onNodeWithTag("artifact_sqlite_table_header").assertIsDisplayed()
                    true
                }
                .getOrDefault(false)
        }
        val blobSize = Formatter.formatShortFileSize(compose.activity, 4L)
        compose.onNodeWithText("items").assertIsDisplayed()
        compose.onNodeWithText("4 columns · 2 rows").assertIsDisplayed()
        compose.onNodeWithText("Alpha").assertIsDisplayed()
        compose.onNodeWithText("9.5").assertIsDisplayed()
        compose.onAllNodesWithText("NULL").assertCountEquals(2)
        compose.onAllNodesWithText("NULL")[0].assertIsDisplayed()
        compose.onNodeWithText("[BLOB, $blobSize]").assertIsDisplayed()
    }

    @Test
    fun tableDetailOpensSchemaSheetWithPrimaryKeyAndDismisses() {
        val db =
            createDatabase(
                "schema.sqlite",
                "CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT)",
            )
        val schemaObject =
            SqliteSchemaObject(
                name = "users",
                kind = SqliteObjectKind.Table,
                columns =
                    listOf(
                        SqliteColumn("id", "INTEGER", true),
                        SqliteColumn("name", "TEXT", false),
                    ),
                rowCount = 0,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay = sampleOverlay(db, schemaObject),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        compose.onNodeWithTag("artifact_sqlite_schema_button").performClick()
        compose.onNodeWithTag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.onNodeWithText("Schema").assertIsDisplayed()
        compose.onNodeWithText("INTEGER · Primary key").assertIsDisplayed()
        compose.onNodeWithText("TEXT").assertIsDisplayed()
    }

    @Test
    fun tableDetailSchemaSheetShowsEmptyMessageWhenNoColumns() {
        val schemaObject =
            SqliteSchemaObject(
                name = "broken_view",
                kind = SqliteObjectKind.View,
                columns = emptyList(),
            )
        val dummyFile = temporary.newFile("missing.sqlite")

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay = sampleOverlay(dummyFile, schemaObject),
                        wide = false,
                        onBack = {},
                        readPage = { _, _ -> SqliteTableReadResult.Failed },
                    )
                }
            }
        }

        compose.onNodeWithTag("artifact_sqlite_schema_button").performClick()
        compose.onNodeWithTag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.onNodeWithText("No column details available").assertIsDisplayed()
    }

    @Test
    fun tableDetailCopiesTableAsTsvAndShowsFeedback() {
        val schemaObject =
            SqliteSchemaObject(
                name = "export_me",
                kind = SqliteObjectKind.Table,
                columns =
                    listOf(
                        SqliteColumn("id", "INTEGER", true),
                        SqliteColumn("note", "TEXT", false),
                        SqliteColumn("raw", "BLOB", false),
                    ),
            )
        val page =
            SqliteTablePage(
                columns = schemaObject.columns,
                rows =
                    listOf(
                        listOf(
                            SqliteCellValue.Number("1"),
                            SqliteCellValue.Text("Line 1\nLine 2"),
                            SqliteCellValue.Blob(4L),
                        ),
                        listOf(
                            SqliteCellValue.Number("2"),
                            SqliteCellValue.Null,
                            SqliteCellValue.Null,
                        ),
                    ),
                truncatedRows = false,
                truncatedColumns = false,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay = sampleOverlay(temporary.newFile("copy.sqlite"), schemaObject),
                        wide = false,
                        onBack = {},
                        readPage = { _, _ -> SqliteTableReadResult.Ready(page) },
                    )
                }
            }
        }

        val blobSize = Formatter.formatShortFileSize(compose.activity, 4L)
        compose.onNodeWithTag("artifact_sqlite_copy_button").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals(
            "id\tnote\traw\n1\tLine 1 Line 2\t[BLOB, $blobSize]\n2\tNULL\tNULL",
            clipboard(),
        )
    }

    @Test
    fun tableDetailTruncationNoticeRespectsCanExport() {
        val schemaObject =
            SqliteSchemaObject(
                name = "wide_table",
                kind = SqliteObjectKind.Table,
                columns = listOf(SqliteColumn("c1", "INTEGER", false)),
            )
        val truncatedPage =
            SqliteTablePage(
                columns = schemaObject.columns,
                rows = listOf(listOf(SqliteCellValue.Number("1"))),
                truncatedRows = true,
                truncatedColumns = true,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay =
                            sampleOverlay(
                                temporary.newFile("trunc.sqlite"),
                                schemaObject,
                                canExport = false,
                            ),
                        wide = false,
                        onBack = {},
                        canExport = false,
                        readPage = { _, _ -> SqliteTableReadResult.Ready(truncatedPage) },
                    )
                }
            }
        }

        compose.onNodeWithText("Showing first 1 rows and 1 columns.").assertIsDisplayed()
    }

    @Test
    fun tableDetailTruncationNoticeIncludesExportGuidanceWhenExportable() {
        val schemaObject =
            SqliteSchemaObject(
                name = "wide_table_export",
                kind = SqliteObjectKind.Table,
                columns = listOf(SqliteColumn("c1", "INTEGER", false)),
            )
        val truncatedPage =
            SqliteTablePage(
                columns = schemaObject.columns,
                rows = listOf(listOf(SqliteCellValue.Number("1"))),
                truncatedRows = false,
                truncatedColumns = true,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay =
                            sampleOverlay(
                                temporary.newFile("trunc_exp.sqlite"),
                                schemaObject,
                                canExport = true,
                            ),
                        wide = false,
                        onBack = {},
                        canExport = true,
                        readPage = { _, _ -> SqliteTableReadResult.Ready(truncatedPage) },
                    )
                }
            }
        }

        compose
            .onNodeWithText(
                "Showing first 1 columns. Save or open the file for the full table.",
            )
            .assertIsDisplayed()
    }

    @Test
    fun tableDetailShowsEmptyStateAndDisablesCopy() {
        val schemaObject =
            SqliteSchemaObject(
                name = "empty_tbl",
                kind = SqliteObjectKind.Table,
                columns = listOf(SqliteColumn("id", "INTEGER", true)),
            )
        val emptyPage =
            SqliteTablePage(
                columns = schemaObject.columns,
                rows = emptyList(),
                truncatedRows = false,
                truncatedColumns = false,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay = sampleOverlay(temporary.newFile("empty_ui.sqlite"), schemaObject),
                        wide = false,
                        onBack = {},
                        readPage = { _, _ -> SqliteTableReadResult.Ready(emptyPage) },
                    )
                }
            }
        }

        compose
            .onNodeWithText(compose.activity.getString(R.string.artifact_sqlite_table_empty))
            .assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_copy_button").assertIsNotEnabled()
        compose.onNodeWithTag("artifact_sqlite_find_button").assertDoesNotExist()
    }

    @Test
    fun tableDetailShowsFailureStateWithoutRetry() {
        val schemaObject =
            SqliteSchemaObject(
                name = "broken_tbl",
                kind = SqliteObjectKind.Table,
                columns = listOf(SqliteColumn("id", "INTEGER", true)),
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay = sampleOverlay(temporary.newFile("fail_ui.sqlite"), schemaObject),
                        wide = false,
                        onBack = {},
                        readPage = { _, _ -> SqliteTableReadResult.Failed },
                    )
                }
            }
        }

        compose
            .onNodeWithText(compose.activity.getString(R.string.artifact_sqlite_table_load_failed))
            .assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_copy_button").assertIsNotEnabled()
        compose.onNodeWithTag("artifact_sqlite_find_button").assertDoesNotExist()
    }

    @Test
    fun tableDetailFiltersRowsHighlightsMatchesShowsEmptyStateAndPreservesFullCopy() {
        val schemaObject =
            SqliteSchemaObject(
                name = "events",
                kind = SqliteObjectKind.Table,
                columns =
                    listOf(
                        SqliteColumn("id", "INTEGER", true),
                        SqliteColumn("label", "TEXT", false),
                    ),
            )
        val page =
            SqliteTablePage(
                columns = schemaObject.columns,
                rows =
                    listOf(
                        listOf(SqliteCellValue.Number("1"), SqliteCellValue.Text("Alpha")),
                        listOf(SqliteCellValue.Number("2"), SqliteCellValue.Text("Beta")),
                        listOf(SqliteCellValue.Number("3"), SqliteCellValue.Null),
                    ),
                truncatedRows = false,
                truncatedColumns = false,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay = sampleOverlay(temporary.newFile("find.sqlite"), schemaObject),
                        wide = false,
                        onBack = {},
                        readPage = { _, _ -> SqliteTableReadResult.Ready(page) },
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_find_button"), 5_000)
        compose.onNodeWithTag("artifact_sqlite_find_button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)

        compose.onNodeWithTag("artifact_find_input").performTextInput("beta")
        compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)
        compose.onNodeWithText("Beta").assertIsDisplayed()
        compose.onNodeWithText("Alpha").assertDoesNotExist()

        compose.onNodeWithTag("artifact_find_input").performTextReplacement("missing")
        compose.waitUntilExactlyOneExists(hasText("0 / 3"), 5_000)
        compose.onNodeWithTag("artifact_sqlite_table_header").assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_empty_filter").assertIsDisplayed()

        // Close Find, restore rows, and verify Copy table still exports the full previewed table.
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.artifact_find_close),
            )
            .performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_copy_button"), 5_000)
        compose.onNodeWithText("Alpha").assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_copy_button").performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals("id\tlabel\n1\tAlpha\n2\tBeta\n3\tNULL", clipboard())
    }

    @Test
    fun tableDetailSortsColumnsKeepsNullLastAndComposesWithRowFilter() {
        val schemaObject =
            SqliteSchemaObject(
                name = "scores",
                kind = SqliteObjectKind.Table,
                columns =
                    listOf(
                        SqliteColumn("owner", "TEXT", false),
                        SqliteColumn("score", "REAL", false),
                    ),
            )
        val page =
            SqliteTablePage(
                columns = schemaObject.columns,
                rows =
                    listOf(
                        listOf(SqliteCellValue.Text("Cara"), SqliteCellValue.Number("10")),
                        listOf(SqliteCellValue.Text("Dan"), SqliteCellValue.Null),
                        listOf(SqliteCellValue.Text("Ada"), SqliteCellValue.Number("2")),
                        listOf(SqliteCellValue.Text("Bob"), SqliteCellValue.Number("-5")),
                    ),
                truncatedRows = false,
                truncatedColumns = false,
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay = sampleOverlay(temporary.newFile("sort.sqlite"), schemaObject),
                        wide = false,
                        onBack = {},
                        readPage = { _, _ -> SqliteTableReadResult.Ready(page) },
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_header_1"), 5_000)
        val scoreHeader = compose.onNodeWithTag("artifact_sqlite_header_1")

        // Ascending: Bob (-5), Ada (2), Cara (10), Dan (NULL last).
        scoreHeader.performClick()
        compose.waitUntil(5_000) {
            val bobTop = compose.onNodeWithText("Bob").getUnclippedBoundsInRoot().top
            val adaTop = compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top
            val caraTop = compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
            val danTop = compose.onNodeWithText("Dan").getUnclippedBoundsInRoot().top
            bobTop < adaTop && adaTop < caraTop && caraTop < danTop
        }
        scoreHeader.assert(
            hasStateDescription(
                compose.activity.getString(R.string.artifact_table_sorted_ascending),
            ),
        )

        // Descending: Cara (10), Ada (2), Bob (-5), Dan (NULL still last).
        scoreHeader.performClick()
        compose.waitUntil(5_000) {
            val caraTop = compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
            val adaTop = compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top
            val bobTop = compose.onNodeWithText("Bob").getUnclippedBoundsInRoot().top
            val danTop = compose.onNodeWithText("Dan").getUnclippedBoundsInRoot().top
            caraTop < adaTop && adaTop < bobTop && bobTop < danTop
        }

        // Compose with Find ("a" matches Cara, Dan, Ada — ordered Cara, Ada, Dan descending).
        compose.onNodeWithTag("artifact_sqlite_find_button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("a")
        compose.waitUntilExactlyOneExists(hasText("3 / 4"), 5_000)
        compose.onNodeWithText("Bob").assertDoesNotExist()
        assertTrue(
            compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top <
                compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top,
        )
        assertTrue(
            compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top <
                compose.onNodeWithText("Dan").getUnclippedBoundsInRoot().top,
        )

        // Close Find and perform 3rd click on score: clears sort back to original row order.
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.artifact_find_close),
            )
            .performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_table_toolbar"), 5_000)
        scoreHeader.performClick()
        compose.waitUntil(5_000) {
            runCatching {
                    val caraTop = compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
                    val danTop = compose.onNodeWithText("Dan").getUnclippedBoundsInRoot().top
                    val adaTop = compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top
                    val bobTop = compose.onNodeWithText("Bob").getUnclippedBoundsInRoot().top
                    caraTop < danTop && danTop < adaTop && adaTop < bobTop
                }
                .getOrDefault(false)
        }
        scoreHeader.assert(
            hasStateDescription(compose.activity.getString(R.string.artifact_table_not_sorted)),
        )
    }

    @Test
    fun tableDetailBackPrecedenceClosesFindBeforeWideFullscreenAndExit() {
        val schemaObject =
            SqliteSchemaObject(
                name = "wide_find",
                kind = SqliteObjectKind.Table,
                columns = listOf(SqliteColumn("name", "TEXT", false)),
            )
        val page =
            SqliteTablePage(
                columns = schemaObject.columns,
                rows =
                    listOf(
                        listOf(SqliteCellValue.Text("Alpha")),
                        listOf(SqliteCellValue.Text("Beta")),
                    ),
                truncatedRows = false,
                truncatedColumns = false,
            )
        var exitCount = 0

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    SqliteTableDetailScreen(
                        overlay =
                            sampleOverlay(
                                temporary.newFile("wide_back.sqlite"),
                                schemaObject,
                                initiallyExpanded = true,
                            ),
                        wide = true,
                        onBack = { exitCount += 1 },
                        readPage = { _, _ -> SqliteTableReadResult.Ready(page) },
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_find_button"), 5_000)
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(MediaR.string.artifact_preview_collapse),
            )
            .assertIsDisplayed()

        compose.onNodeWithTag("artifact_sqlite_find_button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)

        // First Back closes Find, leaving wide fullscreen expanded.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_table_toolbar"), 5_000)
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(MediaR.string.artifact_preview_collapse),
            )
            .assertIsDisplayed()
        assertEquals(0, exitCount)

        // Second Back exits wide fullscreen without popping the overlay.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(5_000) {
            runCatching {
                    compose
                        .onNodeWithContentDescription(
                            compose.activity.getString(MediaR.string.artifact_preview_expand),
                        )
                        .assertIsDisplayed()
                    true
                }
                .getOrDefault(false)
        }
        assertEquals(0, exitCount)
    }

    @Test
    fun overviewConsumesReturnFocusKeyWhenActive() {
        var consumed = false
        val users =
            SqliteSchemaObject(
                name = "users",
                kind = SqliteObjectKind.Table,
                columns = listOf(SqliteColumn("id", "INTEGER", true)),
                rowCount = 1,
            )
        val index = SqliteDatabaseIndex(fileSizeBytes = 4096L, objects = listOf(users))

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    ArtifactSqliteOverviewBody(
                        index = index,
                        active = true,
                        onOpenObject = {},
                        returnFocusKey = users.key,
                        onReturnFocusConsumed = { consumed = true },
                    )
                }
            }
        }

        compose.waitUntil(5_000) { consumed }
        assertTrue(consumed)
    }
}
