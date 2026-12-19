package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.feature.artifacts.R
import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
    ): SqliteTableOverlay =
        SqliteTableOverlay(
            openerArtifactId = "artifact-1",
            parentOverlayId = null,
            databaseName = file.name,
            databaseFile = file,
            schemaObject = schemaObject,
            canExport = canExport,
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
