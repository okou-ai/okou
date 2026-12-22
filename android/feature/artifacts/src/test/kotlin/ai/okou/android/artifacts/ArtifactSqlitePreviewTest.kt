package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.artifacts.R
import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.platform.app.InstrumentationRegistry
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
            databaseFile = file,
            schemaObject = schemaObject,
            canExport = canExport,
            initiallyExpanded = initiallyExpanded,
        )

    private fun renderTableDetail(
        overlay: () -> SqliteTableOverlay,
        wide: Boolean = false,
        dark: Boolean = false,
        onBack: () -> Unit = {},
        inputMode: InputModeManager? = null,
        readPage: (suspend (File, SqliteSchemaObject) -> SqliteTableReadResult)? = null,
    ) {
        compose.setContent {
            val locals = buildList {
                add(LocalDestinationInteractive provides true)
                if (inputMode != null) add(LocalInputModeManager provides inputMode)
            }
            CompositionLocalProvider(*locals.toTypedArray()) {
                OkouTheme(dark = dark) {
                    val current = overlay()
                    if (readPage != null) {
                        SqliteTableDetailScreen(
                            overlay = current,
                            wide = wide,
                            onBack = onBack,
                            canExport = current.canExport,
                            readPage = readPage,
                        )
                    } else {
                        SqliteTableDetailScreen(
                            overlay = current,
                            wide = wide,
                            onBack = onBack,
                            canExport = current.canExport,
                        )
                    }
                }
            }
        }
    }

    private fun tableSchema(
        name: String,
        vararg columns: SqliteColumn,
        kind: SqliteObjectKind = SqliteObjectKind.Table,
        rowCount: Int? = null,
        rowCountCapped: Boolean = false,
    ): SqliteSchemaObject =
        SqliteSchemaObject(
            name = name,
            kind = kind,
            columns = columns.toList(),
            rowCount = rowCount,
            rowCountCapped = rowCountCapped,
        )

    private fun waitUntilAsserts(block: () -> Unit) {
        compose.waitUntil(5_000) {
            runCatching {
                    block()
                    true
                }
                .getOrDefault(false)
        }
    }

    private fun waitUntilRowOrder(vararg labels: String) {
        compose.waitUntil(5_000) {
            runCatching {
                    labels
                        .map { compose.onNodeWithText(it).getUnclippedBoundsInRoot().top }
                        .zipWithNext()
                        .all { (first, second) -> first < second }
                }
                .getOrDefault(false)
        }
    }

    private fun renderTableDetail(
        file: File,
        schemaObject: SqliteSchemaObject,
        wide: Boolean = false,
        dark: Boolean = false,
        canExport: Boolean = true,
        initiallyExpanded: Boolean = false,
        onBack: () -> Unit = {},
        inputMode: InputModeManager? = null,
        readPage: (suspend (File, SqliteSchemaObject) -> SqliteTableReadResult)? = null,
    ) {
        val overlay = sampleOverlay(file, schemaObject, canExport, initiallyExpanded)
        renderTableDetail({ overlay }, wide, dark, onBack, inputMode, readPage)
    }

    private fun renderTablePage(
        fileName: String,
        schemaObject: SqliteSchemaObject,
        rows: List<List<SqliteCellValue>>,
        wide: Boolean = false,
        dark: Boolean = false,
        initiallyExpanded: Boolean = false,
        onBack: () -> Unit = {},
        inputMode: InputModeManager? = null,
    ) {
        val page =
            SqliteTablePage(
                columns = schemaObject.columns,
                rows = rows,
                truncatedRows = false,
                truncatedColumns = false,
            )
        renderTableDetail(
            file = temporary.newFile(fileName),
            schemaObject = schemaObject,
            wide = wide,
            dark = dark,
            initiallyExpanded = initiallyExpanded,
            onBack = onBack,
            inputMode = inputMode,
            readPage = { _, _ -> SqliteTableReadResult.Ready(page) },
        )
    }

    @Test
    fun overviewRendersSummarySectionsAndDisablesVirtualTables() {
        val opened = mutableListOf<String>()
        val users =
            tableSchema(
                "users",
                SqliteColumn("id", "INTEGER", true),
                rowCount = 1_000,
                rowCountCapped = true,
            )
        val activeUsers =
            tableSchema(
                "active_users",
                SqliteColumn("id", "INTEGER", false),
                kind = SqliteObjectKind.View,
            )
        val docsFts = tableSchema("docs_fts", kind = SqliteObjectKind.VirtualTable)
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
            tableSchema(
                "items",
                SqliteColumn("id", "INTEGER", true),
                SqliteColumn("score", "REAL", false),
                SqliteColumn("note", "TEXT", false),
                SqliteColumn("raw", "BLOB", false),
                rowCount = 2,
            )

        renderTableDetail(db, schemaObject)

        waitUntilAsserts {
            compose.onNodeWithTag("artifact_sqlite_table_header").assertIsDisplayed()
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
            tableSchema(
                "users",
                SqliteColumn("id", "INTEGER", true),
                SqliteColumn("name", "TEXT", false),
                rowCount = 0,
            )

        renderTableDetail(db, schemaObject)

        compose.onNodeWithTag("artifact_sqlite_schema_button").performClick()
        compose.onNodeWithTag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.onNodeWithText("Schema").assertIsDisplayed()
        compose.onNodeWithText("INTEGER · Primary key").assertIsDisplayed()
        compose.onNodeWithText("TEXT").assertIsDisplayed()
    }

    @Test
    fun tableDetailSchemaSheetShowsEmptyMessageWhenNoColumns() {
        renderTableDetail(
            temporary.newFile("missing.sqlite"),
            tableSchema("broken_view", kind = SqliteObjectKind.View),
            readPage = { _, _ -> SqliteTableReadResult.Failed },
        )

        compose.onNodeWithTag("artifact_sqlite_schema_button").performClick()
        compose.onNodeWithTag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.onNodeWithText("No column details available").assertIsDisplayed()
    }

    @Test
    fun tableDetailCopiesTableAsTsvAndShowsFeedback() {
        val schemaObject =
            tableSchema(
                "export_me",
                SqliteColumn("id", "INTEGER", true),
                SqliteColumn("note", "TEXT", false),
                SqliteColumn("raw", "BLOB", false),
            )
        renderTablePage(
            "copy.sqlite",
            schemaObject,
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
        )

        val blobSize = Formatter.formatShortFileSize(compose.activity, 4L)
        compose.onNodeWithTag("artifact_sqlite_copy_button").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals(
            "id\tnote\traw\n1\tLine 1 Line 2\t[BLOB, $blobSize]\n2\tNULL\tNULL",
            clipboard(),
        )
    }

    @Test
    fun tableDetailTruncationNoticeRespectsCanExportAndGuidance() {
        val nonExportableSchema = tableSchema("wide_table", SqliteColumn("c1", "INTEGER", false))
        val exportableSchema =
            tableSchema("wide_table_export", SqliteColumn("c1", "INTEGER", false))
        val pages =
            mapOf(
                nonExportableSchema.name to
                    SqliteTablePage(
                        columns = nonExportableSchema.columns,
                        rows = listOf(listOf(SqliteCellValue.Number("1"))),
                        truncatedRows = true,
                        truncatedColumns = true,
                    ),
                exportableSchema.name to
                    SqliteTablePage(
                        columns = exportableSchema.columns,
                        rows = listOf(listOf(SqliteCellValue.Number("1"))),
                        truncatedRows = false,
                        truncatedColumns = true,
                    ),
            )
        val overlay =
            mutableStateOf(
                sampleOverlay(
                    temporary.newFile("trunc.sqlite"),
                    nonExportableSchema,
                    canExport = false,
                ),
            )
        renderTableDetail(
            overlay = { overlay.value },
            readPage = { _, schema -> SqliteTableReadResult.Ready(pages.getValue(schema.name)) },
        )

        compose.onNodeWithText("Showing first 1 rows and 1 columns.").assertIsDisplayed()

        compose.runOnIdle {
            overlay.value =
                sampleOverlay(
                    temporary.newFile("trunc_exp.sqlite"),
                    exportableSchema,
                    canExport = true,
                )
        }
        compose
            .onNodeWithText(
                "Showing first 1 columns. Save or open the file for the full table.",
            )
            .assertIsDisplayed()
    }

    @Test
    fun tableDetailShowsEmptyAndFailureStatesWithoutCopyOrFind() {
        val emptySchema = tableSchema("empty_tbl", SqliteColumn("id", "INTEGER", true))
        val failedSchema = tableSchema("broken_tbl", SqliteColumn("id", "INTEGER", true))
        val overlay =
            mutableStateOf(sampleOverlay(temporary.newFile("empty_ui.sqlite"), emptySchema))
        renderTableDetail(
            overlay = { overlay.value },
            readPage = { _, schema ->
                if (schema.name == emptySchema.name) {
                    SqliteTableReadResult.Ready(
                        SqliteTablePage(
                            columns = schema.columns,
                            rows = emptyList(),
                            truncatedRows = false,
                            truncatedColumns = false,
                        ),
                    )
                } else {
                    SqliteTableReadResult.Failed
                }
            },
        )

        compose
            .onNodeWithText(compose.activity.getString(R.string.artifact_sqlite_table_empty))
            .assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_copy_button").assertIsNotEnabled()
        compose.onNodeWithTag("artifact_sqlite_find_button").assertDoesNotExist()

        compose.runOnIdle {
            overlay.value = sampleOverlay(temporary.newFile("fail_ui.sqlite"), failedSchema)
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
            tableSchema(
                "events",
                SqliteColumn("id", "INTEGER", true),
                SqliteColumn("label", "TEXT", false),
            )
        renderTablePage(
            "find.sqlite",
            schemaObject,
            rows =
                listOf(
                    listOf(SqliteCellValue.Number("1"), SqliteCellValue.Text("Alpha")),
                    listOf(SqliteCellValue.Number("2"), SqliteCellValue.Text("Beta")),
                    listOf(SqliteCellValue.Number("3"), SqliteCellValue.Null),
                ),
        )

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
            tableSchema(
                "scores",
                SqliteColumn("owner", "TEXT", false),
                SqliteColumn("score", "REAL", false),
            )
        renderTablePage(
            "sort.sqlite",
            schemaObject,
            rows =
                listOf(
                    listOf(SqliteCellValue.Text("Cara"), SqliteCellValue.Number("10")),
                    listOf(SqliteCellValue.Text("Dan"), SqliteCellValue.Null),
                    listOf(SqliteCellValue.Text("Ada"), SqliteCellValue.Number("2")),
                    listOf(SqliteCellValue.Text("Bob"), SqliteCellValue.Number("-5")),
                ),
        )

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_header_1"), 5_000)
        val scoreHeader = compose.onNodeWithTag("artifact_sqlite_header_1")

        // Ascending: Bob (-5), Ada (2), Cara (10), Dan (NULL last).
        scoreHeader.performClick()
        waitUntilRowOrder("Bob", "Ada", "Cara", "Dan")
        scoreHeader.assert(
            hasStateDescription(
                compose.activity.getString(R.string.artifact_table_sorted_ascending),
            ),
        )

        // Descending: Cara (10), Ada (2), Bob (-5), Dan (NULL still last).
        scoreHeader.performClick()
        waitUntilRowOrder("Cara", "Ada", "Bob", "Dan")

        // Compose with Find ("a" matches Cara, Dan, Ada — ordered Cara, Ada, Dan descending).
        compose.onNodeWithTag("artifact_sqlite_find_button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("a")
        compose.waitUntilExactlyOneExists(hasText("3 / 4"), 5_000)
        compose.onNodeWithText("Bob").assertDoesNotExist()
        waitUntilRowOrder("Cara", "Ada", "Dan")

        // Close Find and perform 3rd click on score: clears sort back to original row order.
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.artifact_find_close),
            )
            .performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_table_toolbar"), 5_000)
        scoreHeader.performClick()
        waitUntilRowOrder("Cara", "Dan", "Ada", "Bob")
        scoreHeader.assert(
            hasStateDescription(compose.activity.getString(R.string.artifact_table_not_sorted)),
        )
    }

    @Test
    fun tableDetailBackPrecedenceClosesFindBeforeWideFullscreenAndExit() {
        var exitCount = 0
        renderTablePage(
            "wide_back.sqlite",
            tableSchema("wide_find", SqliteColumn("name", "TEXT", false)),
            rows =
                listOf(listOf(SqliteCellValue.Text("Alpha")), listOf(SqliteCellValue.Text("Beta"))),
            wide = true,
            initiallyExpanded = true,
            onBack = { exitCount += 1 },
        )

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
        waitUntilAsserts {
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(MediaR.string.artifact_preview_expand),
                )
                .assertIsDisplayed()
        }
        assertEquals(0, exitCount)
    }

    @Test
    fun overviewConsumesReturnFocusKeyWhenActive() {
        var consumed = false
        val users = tableSchema("users", SqliteColumn("id", "INTEGER", true), rowCount = 1)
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

    @Test
    fun tableDetailSortFromTopAndScrolledPositionKeepsViewportAtTop() {
        val schemaObject =
            tableSchema(
                "tall_metrics",
                SqliteColumn("name", "TEXT", false),
                SqliteColumn("score", "INTEGER", false),
            )
        val rows =
            List(50) { index ->
                listOf(
                    SqliteCellValue.Text("row-${index.toString().padStart(2, '0')}"),
                    SqliteCellValue.Number(index.toString()),
                )
            }
        renderTablePage("tall.sqlite", schemaObject, rows)

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_header_1"), 5_000)
        compose.onNodeWithText("row-00").assertIsDisplayed()
        compose.onNodeWithText("row-49").assertDoesNotExist()

        // Sort ascending, then descending: row-49 moves to index 0 and viewport stays at the top
        // instead of chasing old row-00 to the bottom of the LazyColumn.
        val scoreHeader = compose.onNodeWithTag("artifact_sqlite_header_1")
        scoreHeader.performClick()
        waitUntilAsserts {
            scoreHeader.assert(
                hasStateDescription(
                    compose.activity.getString(R.string.artifact_table_sorted_ascending),
                ),
            )
        }
        scoreHeader.performClick()
        compose.waitUntilExactlyOneExists(hasText("row-49"), 5_000)
        compose.onNodeWithText("row-49").assertIsDisplayed()
        compose.onNodeWithText("row-00").assertDoesNotExist()

        // Scroll near the bottom, then clear sort: viewport returns to the top (row-00).
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(45)
        compose.waitUntilExactlyOneExists(hasText("row-04"), 5_000)
        compose.onNodeWithText("row-49").assertDoesNotExist()

        scoreHeader.performClick()
        compose.waitUntilExactlyOneExists(hasText("row-00"), 5_000)
        compose.onNodeWithText("row-00").assertIsDisplayed()
        compose.onNodeWithText("row-49").assertDoesNotExist()

        // Scroll down again, then filter: viewport returns to the top matching row (row-00).
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(45)
        compose.waitUntilExactlyOneExists(hasText("row-45"), 5_000)
        compose.onNodeWithText("row-00").assertDoesNotExist()

        compose.onNodeWithTag("artifact_sqlite_find_button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("row-0")
        compose.waitUntilExactlyOneExists(hasText("10 / 50"), 5_000)
        compose.onNodeWithText("row-00").assertIsDisplayed()
    }

    @Test
    fun tableDetailFindDismissalRestoresTriggerFocusInKeyboardMode() {
        val keyboardInput =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            renderTablePage(
                "focus.sqlite",
                tableSchema("focus_tbl", SqliteColumn("name", "TEXT", false)),
                rows =
                    listOf(
                        listOf(SqliteCellValue.Text("Alpha")),
                        listOf(SqliteCellValue.Text("Beta")),
                    ),
                inputMode = keyboardInput,
            )

            compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_find_button"), 5_000)
            val findButton = compose.onNodeWithTag("artifact_sqlite_find_button")
            findButton.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            findButton.performKeyInput { pressKey(Key.Enter) }

            compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
            val findInput = compose.onNodeWithTag("artifact_find_input")
            waitUntilAsserts { findInput.assertIsFocused() }
            findInput.performKeyInput { pressKey(Key.Escape) }

            compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_find_button"), 5_000)
            waitUntilAsserts {
                compose.onNodeWithTag("artifact_sqlite_find_button").assertIsFocused()
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi", fontScale = 2f)
    fun tableDetailHeadersKeepStableAndUniformHeightAt320dp200PercentDark() {
        renderTablePage(
            "narrow.sqlite",
            tableSchema(
                "revenue_metrics",
                SqliteColumn("ID", "INTEGER", true),
                SqliteColumn("Monthly recurring revenue total", "REAL", false),
            ),
            rows =
                listOf(
                    listOf(SqliteCellValue.Number("1"), SqliteCellValue.Number("200")),
                    listOf(SqliteCellValue.Number("2"), SqliteCellValue.Number("100")),
                ),
            dark = true,
        )

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_find_button"), 5_000)
        compose.onNodeWithTag("artifact_sqlite_schema_button").assertIsDisplayed()
        compose.onNodeWithTag("artifact_sqlite_copy_button").assertIsDisplayed()

        val header0 = compose.onNodeWithTag("artifact_sqlite_header_0")
        val header1 = compose.onNodeWithTag("artifact_sqlite_header_1")
        val initial0 = header0.getUnclippedBoundsInRoot()
        val initial1 = header1.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >= 48dp header height, got ${initial0.height}",
            initial0.height >= 48.dp,
        )
        assertEquals(initial1.height, initial0.height)

        header1.performClick()
        waitUntilAsserts {
            header1.assert(
                hasStateDescription(
                    compose.activity.getString(R.string.artifact_table_sorted_ascending),
                ),
            )
        }
        val sorted1 = header1.getUnclippedBoundsInRoot()
        assertEquals(initial1.width, sorted1.width)
        assertEquals(initial1.height, sorted1.height)
        assertEquals(sorted1.height, header0.getUnclippedBoundsInRoot().height)

        compose.onNodeWithTag("artifact_sqlite_find_button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar_two_row"), 5_000)
    }
}
