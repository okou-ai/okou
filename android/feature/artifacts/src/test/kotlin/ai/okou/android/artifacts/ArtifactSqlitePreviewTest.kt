@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.SqliteTableOverlay as Overlay
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.feature.artifacts.R
import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.*
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactSqlitePreviewTest : ArtifactPreviewFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun col(name: String, type: String = "TEXT", primaryKey: Boolean = false) =
        SqliteColumn(name, type, primaryKey)

    private fun num(value: String) = SqliteCellValue.Number(value)

    private fun txt(value: String) = SqliteCellValue.Text(value)

    private fun tablePage(
        columns: List<SqliteColumn>,
        rows: List<List<SqliteCellValue>> = emptyList(),
        truncatedRows: Boolean = false,
        truncatedColumns: Boolean = false,
    ) = SqliteTablePage(columns, rows, truncatedRows, truncatedColumns)

    private fun createDatabase(name: String, vararg statements: String): File {
        val file = File(temporary.newFolder(), name)
        BundledSQLiteDriver().open(file.path).use { for (sql in statements) it.execSQL(sql) }
        return file
    }

    private fun sampleOverlay(
        file: File,
        schemaObject: SqliteSchemaObject,
        canExport: Boolean = true,
        initiallyExpanded: Boolean = false,
    ) = Overlay("artifact-1", file, schemaObject, canExport, initiallyExpanded = initiallyExpanded)

    private fun renderOverview(
        index: SqliteDatabaseIndex,
        onOpenObject: (SqliteSchemaObject) -> Unit = {},
    ) = setThemedContent {
        ArtifactSqliteOverviewBody(index, active = true, onOpenObject = onOpenObject)
    }

    private fun largeDatabase(): ArtifactContent.Sqlite {
        val tables = List(200) { tableSchema("table_$it", col("id")) }
        return ArtifactContent.Sqlite(temporary.newFile(), SqliteDatabaseIndex(4096L, tables))
    }

    private fun ArtifactContent.Sqlite.previewSource(problem: ArtifactProblem? = null) =
        ViewerMediaSource.Artifact(
            ArtifactPreviewState("db", null, content = this, problem = problem),
            model = null,
        )

    private fun renderTableDetail(
        overlay: () -> Overlay,
        wide: Boolean = false,
        dark: Boolean = false,
        onBack: () -> Unit = {},
        inputMode: InputModeManager? = null,
        readPage: (suspend (File, SqliteSchemaObject) -> SqliteTableReadResult)? = null,
    ) = compose.setContent {
        CompositionLocalProvider(
            LocalDestinationInteractive provides true,
            LocalInputModeManager provides (inputMode ?: LocalInputModeManager.current),
        ) {
            OkouTheme(dark = dark) {
                val current = overlay()
                if (readPage != null)
                    SqliteTableDetailScreen(current, wide, onBack, current.canExport, readPage)
                else SqliteTableDetailScreen(current, wide, onBack, current.canExport)
            }
        }
    }

    private fun tableSchema(
        name: String,
        vararg columns: SqliteColumn,
        kind: SqliteObjectKind = SqliteObjectKind.Table,
        rowCount: Int? = null,
        rowCountCapped: Boolean = false,
    ) = SqliteSchemaObject(name, kind, columns.toList(), rowCount, rowCountCapped)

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
        val page = tablePage(schemaObject.columns, rows)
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

    private fun openFind(query: String? = null, barTag: String = "artifact_find_input") {
        compose.tag("artifact_sqlite_find_button").performClick()
        compose.awaitTag(barTag)
        if (query != null) compose.tag("artifact_find_input").performTextInput(query)
    }

    private fun closeFind() = compose.desc(compose.str(R.string.artifact_find_close)).performClick()

    private fun SemanticsNodeInteraction.assertStateRes(@StringRes id: Int) =
        assert(hasStateDescription(compose.str(id)))

    @Test
    fun overviewOpensTableRowsAndViewSchemasAndDisablesVirtualTables() {
        val opened = mutableListOf<String>()
        val idColumn = col("id", "INTEGER", primaryKey = true)
        val users = tableSchema("users", idColumn, rowCount = 1_000, rowCountCapped = true)
        val activeUsers =
            tableSchema("active_users", col("id", "INTEGER"), kind = SqliteObjectKind.View)
        val docsFts = tableSchema("docs_fts", kind = SqliteObjectKind.VirtualTable)
        val sqliteDatabaseIndex =
            SqliteDatabaseIndex(12_288L, listOf(users, activeUsers, docsFts), true)
        renderOverview(sqliteDatabaseIndex, onOpenObject = { opened += it.name })

        listOf(
                "artifact_sqlite_summary",
                "artifact_sqlite_truncated_objects",
                "artifact_sqlite_section_tables",
                "artifact_sqlite_section_views",
                "artifact_sqlite_section_unsupported",
            )
            .forEach { compose.tag(it).assertIsDisplayed() }
        compose.text("1 column · 1,000+ rows").assertIsDisplayed()
        compose.text("1 column · View").assertIsDisplayed()
        compose.text("Virtual table · Unsupported").assertIsDisplayed()

        compose.tag("artifact_sqlite_object_docs_fts").assertIsNotEnabled()
        compose.tag("artifact_sqlite_object_users").assertIsEnabled().performClick()
        compose.tag("artifact_sqlite_object_active_users").assertIsEnabled().performClick()

        compose.tag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.text("id").assertIsDisplayed()
        assertEquals(listOf("users"), opened)
    }

    @Test
    @Config(shadows = [NoOpMagnifierShadow::class])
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
                col("id", "INTEGER", primaryKey = true),
                col("score", "REAL"),
                col("note"),
                col("raw", "BLOB"),
                rowCount = 2,
            )

        renderTableDetail(db, schemaObject)

        compose.waitUntilAsserts { compose.tag("artifact_sqlite_table_header").assertIsDisplayed() }
        val blobSize = Formatter.formatShortFileSize(compose.activity, 4L)
        compose.text("items").assertIsDisplayed()
        compose.text("4 columns · 2 rows").assertIsDisplayed()
        val textCell = compose.text("Alpha").assertIsDisplayed()
        compose.text("9.5").assertIsDisplayed()
        compose.onAllNodesWithText("NULL").assertCountEquals(2)
        val nullCell = compose.onAllNodesWithText("NULL")[0].assertIsDisplayed()
        val blobCell = compose.text("[BLOB, $blobSize]").assertIsDisplayed()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        fun checkCellColors() {
            assertEquals(colors.onSurfaceVariant, nullCell.textLayout().layoutInput.style.color)
            assertEquals(colors.onSurfaceVariant, blobCell.textLayout().layoutInput.style.color)
            assertEquals(colors.onSurface, textCell.textLayout().layoutInput.style.color)
        }
        checkCellColors()
        val highlight = OkouLightColors.textSelection.backgroundColor.toArgb()
        val point = nullCell.textLayout().getBoundingBox(1).center
        nullCell.performTouchInput { longClick(point) }
        checkCellColors()
        assertTrue(highlight in nullCell.captureToImage().toPixelMap().buffer)
        nullCell.performTouchInput { click(point) }
        checkCellColors()
        assertFalse(highlight in nullCell.captureToImage().toPixelMap().buffer)
    }

    @Test
    fun tableDetailKeepsVirtualColumnsInTheSchemaOnly() {
        val db =
            createDatabase(
                "schema.sqlite",
                "CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT, " +
                    "initial TEXT AS (substr(name, 1, 1)) VIRTUAL)",
                "INSERT INTO users (name) VALUES ('Ada')",
            )
        renderTableDetail(
            db,
            tableSchema(
                "users",
                col("id", "INTEGER", primaryKey = true),
                col("name"),
                col("initial"),
                rowCount = 1,
            ),
        )

        compose.awaitTag("artifact_sqlite_table_header")
        compose.text("Ada").assertIsDisplayed()
        compose.text("initial").assertDoesNotExist()
        compose.tag("artifact_sqlite_schema_button").performClick()
        compose.tag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.text("Schema").assertIsDisplayed()
        compose.text("INTEGER · Primary key").assertIsDisplayed()
        compose.text("initial").assertIsDisplayed()
        compose.onAllNodesWithText("TEXT").assertCountEquals(2)
    }

    @Test
    fun viewSchemaSheetShowsEmptyMessageWhenNoColumns() {
        val view = tableSchema("broken_view", kind = SqliteObjectKind.View)
        renderOverview(SqliteDatabaseIndex(4096L, listOf(view)))

        compose.tag("artifact_sqlite_object_broken_view").performClick()
        compose.tag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.text("No column details available").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi", fontScale = 1.5f)
    fun gridKeepsItsPositionWhenTheTruncationNoticeWraps() {
        assertGridPositionAcrossRead(rowCount = 401, truncated = true)
        val notice = compose.tag("artifact_sqlite_truncation_notice").assertIsDisplayed()
        assertTrue(notice.textLayout().lineCount > 1)
    }

    @Test
    fun schemaOnlyColumnDoesNotReserveANoticeAtTheCellLimit() {
        assertGridPositionAcrossRead(rowCount = 400, truncated = false)
        compose.tag("artifact_sqlite_truncation_notice").assertDoesNotExist()
    }

    private fun assertGridPositionAcrossRead(rowCount: Int, truncated: Boolean) {
        // Ten stored columns fit 400 rows, even when virtual columns fill the schema.
        val columns = List(10) { col("c$it") }
        val schema =
            SqliteSchemaObject(
                "items",
                SqliteObjectKind.Table,
                columns + List(MAX_SQLITE_COLUMNS - columns.size) { col("computed$it") },
                rowCount = rowCount,
                hasMoreColumns = true,
                storedColumnCount = columns.size,
            )
        val result = CompletableDeferred<SqliteTableReadResult>()
        renderTableDetail(
            temporary.newFile("pending.sqlite"),
            schema,
            readPage = { _, _ -> result.await() },
        )
        compose.awaitTag("artifact_sqlite_table_loading")
        compose.text("Showing first", substring = true).assertDoesNotExist()
        compose.tag("artifact_sqlite_copy_button").assertIsNotEnabled()
        val loading =
            compose
                .onNodeWithTag("artifact_sqlite_loading_header", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()

        val rows = List(400) { List(columns.size) { txt("x") } }
        result.complete(
            SqliteTableReadResult.Ready(tablePage(columns, rows, truncatedRows = truncated)),
        )
        compose.awaitTag("artifact_sqlite_table_header")
        val loaded = compose.tag("artifact_sqlite_table_header").getUnclippedBoundsInRoot()
        assertEquals(loading.top, loaded.top)
        compose.tag("artifact_sqlite_copy_button").assertIsEnabled()
    }

    @Test
    fun tableDetailTruncationNoticeRespectsCanExportAndGuidance() {
        val nonExportableSchema = tableSchema("wide_table", col("c1", "INTEGER"))
        val exportableSchema = tableSchema("wide_table_export", col("c1", "INTEGER"))
        val pages =
            mapOf(
                nonExportableSchema.name to
                    tablePage(
                        nonExportableSchema.columns,
                        listOf(listOf(num("1"))),
                        truncatedRows = true,
                        truncatedColumns = true,
                    ),
                exportableSchema.name to
                    tablePage(
                        exportableSchema.columns,
                        listOf(listOf(num("1"))),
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

        compose.text("Showing first 1 rows and 1 columns.").assertIsDisplayed()

        compose.runOnIdle {
            overlay.value = sampleOverlay(temporary.newFile("trunc_exp.sqlite"), exportableSchema)
        }
        compose
            .text("Showing first 1 columns. Save or open the file for the full table.")
            .assertIsDisplayed()
    }

    @Test
    fun tableDetailShowsEmptyAndFailureStatesWithoutCopyOrFind() {
        val emptySchema = tableSchema("empty_tbl", col("id", "INTEGER", primaryKey = true))
        val failedSchema = tableSchema("broken_tbl", col("id", "INTEGER", primaryKey = true))
        val overlay =
            mutableStateOf(sampleOverlay(temporary.newFile("empty_ui.sqlite"), emptySchema))
        renderTableDetail(
            overlay = { overlay.value },
            readPage = { _, schema ->
                if (schema.name == emptySchema.name)
                    SqliteTableReadResult.Ready(tablePage(schema.columns))
                else SqliteTableReadResult.Failed
            },
        )

        compose.text(compose.str(R.string.artifact_sqlite_table_empty)).assertIsDisplayed()
        compose.tag("artifact_sqlite_copy_button").assertIsNotEnabled()
        compose.tag("artifact_sqlite_find_button").assertDoesNotExist()

        compose.runOnIdle {
            overlay.value = sampleOverlay(temporary.newFile("fail_ui.sqlite"), failedSchema)
        }
        compose.text(compose.str(R.string.artifact_sqlite_table_load_failed)).assertIsDisplayed()
        compose.tag("artifact_sqlite_copy_button").assertIsNotEnabled()
        compose.tag("artifact_sqlite_find_button").assertDoesNotExist()
    }

    @Test
    fun tableDetailFiltersRowsHighlightsMatchesShowsEmptyStateAndPreservesFullCopy() {
        renderTablePage(
            "find.sqlite",
            tableSchema("events", col("id", "INTEGER", primaryKey = true), col("label")),
            rows =
                listOf(
                    listOf(num("1"), txt("Alpha")),
                    listOf(num("2"), txt("Beta")),
                    listOf(num("3"), SqliteCellValue.Null),
                ),
        )

        compose.awaitTag("artifact_sqlite_find_button")
        openFind(query = "beta", barTag = "artifact_find_bar")
        compose.awaitText("1 / 3")
        compose.text("Beta").assertIsDisplayed()
        compose.text("Alpha").assertDoesNotExist()

        compose.tag("artifact_find_input").performTextReplacement("missing")
        compose.awaitText("0 / 3")
        compose.tag("artifact_sqlite_table_header").assertIsDisplayed()
        compose.tag("artifact_sqlite_empty_filter").assertIsDisplayed()

        // Close Find, restore rows, and verify Copy table still exports the full previewed table.
        closeFind()
        compose.awaitTag("artifact_sqlite_copy_button")
        compose.text("Alpha").assertIsDisplayed()
        compose.tag("artifact_sqlite_copy_button").performClick()
        compose.waitUntil(5_000) { compose.clipboardText() != null }
        assertEquals("id\tlabel\n1\tAlpha\n2\tBeta\n3\tNULL", compose.clipboardText())
    }

    @Test
    fun tableDetailSortsColumnsKeepsNullLastAndComposesWithRowFilter() {
        renderTablePage(
            "sort.sqlite",
            tableSchema("scores", col("owner"), col("score", "REAL")),
            rows =
                listOf(
                    listOf(txt("Cara"), num("10")),
                    listOf(txt("Dan"), SqliteCellValue.Null),
                    listOf(txt("Ada"), num("2")),
                    listOf(txt("Bob"), num("-5")),
                ),
        )

        compose.awaitTag("artifact_sqlite_header_1")
        val scoreHeader = compose.tag("artifact_sqlite_header_1")

        // Ascending: Bob (-5), Ada (2), Cara (10), Dan (NULL last).
        scoreHeader.performClick()
        compose.waitUntilRowOrder("Bob", "Ada", "Cara", "Dan")
        scoreHeader.assertStateRes(R.string.artifact_table_sorted_ascending)

        // Descending: Cara (10), Ada (2), Bob (-5), Dan (NULL still last).
        scoreHeader.performClick()
        compose.waitUntilRowOrder("Cara", "Ada", "Bob", "Dan")

        // Compose with Find ("a" matches Cara, Dan, Ada — ordered Cara, Ada, Dan descending).
        openFind(query = "a")
        compose.awaitText("3 / 4")
        compose.text("Bob").assertDoesNotExist()
        compose.waitUntilRowOrder("Cara", "Ada", "Dan")

        // Close Find and perform 3rd click on score: clears sort back to original row order.
        closeFind()
        compose.awaitTag("artifact_sqlite_table_toolbar")
        scoreHeader.performClick()
        compose.waitUntilRowOrder("Cara", "Dan", "Ada", "Bob")
        scoreHeader.assertStateRes(R.string.artifact_table_not_sorted)
    }

    @Test
    fun tableDetailBackPrecedenceClosesFindBeforeWideFullscreenAndExit() {
        var exitCount = 0
        renderTablePage(
            "wide_back.sqlite",
            tableSchema("wide_find", col("name")),
            rows = listOf(listOf(txt("Alpha")), listOf(txt("Beta"))),
            wide = true,
            initiallyExpanded = true,
            onBack = { exitCount += 1 },
        )

        compose.awaitTag("artifact_sqlite_find_button")
        compose.desc(compose.str(MediaR.string.artifact_preview_collapse)).assertIsDisplayed()

        openFind(barTag = "artifact_find_bar")

        // First Back closes Find, leaving wide fullscreen expanded.
        compose.pressBack()
        compose.awaitTag("artifact_sqlite_table_toolbar")
        compose.desc(compose.str(MediaR.string.artifact_preview_collapse)).assertIsDisplayed()
        assertEquals(0, exitCount)

        // Second Back exits wide fullscreen without popping the overlay.
        compose.pressBack()
        compose.waitUntilAsserts {
            compose.desc(compose.str(MediaR.string.artifact_preview_expand)).assertIsDisplayed()
        }
        assertEquals(0, exitCount)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi", fontScale = 2f)
    fun overviewBoundsInitialRowWorkAndScrollsBetweenSummaryAndFeedbackInsidePager() {
        val file = temporary.newFile("tables.sqlite")
        val columns = listOf(col("id"))
        val formatted = mutableSetOf<Int>()
        fun measuredDatabase(count: Int): ArtifactContent.Sqlite {
            val tables =
                List(count) { i ->
                    // Include prefetched subtitles even if the row never reaches semantics.
                    val observed =
                        object : List<SqliteColumn> by columns {
                            override val size: Int
                                get() {
                                    formatted += i
                                    return columns.size
                                }
                        }
                    SqliteSchemaObject(
                        "table_$i",
                        SqliteObjectKind.Table,
                        observed,
                        rowCount = 1,
                        storedColumnCount = columns.size,
                    )
                }
            return ArtifactContent.Sqlite(file, SqliteDatabaseIndex(4096L, tables))
        }
        val databases = listOf(5, 200).map(::measuredDatabase)
        var current by mutableStateOf(databases.first())
        setThemedContent {
            HorizontalPager(rememberPagerState(pageCount = { 2 }), Modifier.fillMaxSize()) { page ->
                if (page == 0) {
                    key(current.index.tables.size) {
                        ArtifactPreview(
                            current.previewSource(ArtifactProblem.Temporary),
                            rememberScrollState(),
                            wide = false,
                            chrome = ViewerPageChrome(),
                        )
                    }
                } else Text("Next document")
            }
        }

        val list = tag("artifact_preview_surface")
        for (database in databases) {
            if (current !== database) {
                updateAndSettle {
                    formatted.clear()
                    current = database
                }
            }
            val count = database.index.tables.size
            tag("artifact_sqlite_summary").assertIsDisplayed()
            tag("artifact_sqlite_object_table_0").assertIsDisplayed().assertWidthIsEqualTo(280.dp)
            val rows = compose.onAllNodes(hasText("table_", substring = true)).fetchSemanticsNodes()
            val sample = "SQLite tables=$count, mounted=${rows.size}, subtitles=${formatted.size}"
            println(sample)
            assertTrue(sample, rows.size in 1..10)
            assertTrue(sample, formatted.size in rows.size..minOf(count, 10))
            if (count == 200) tag("artifact_sqlite_object_table_199").assertDoesNotExist()
            list.performScrollToKey(database.index.tables.last().key)
            tag("artifact_sqlite_object_table_${count - 1}").assertIsDisplayed()
            text(compose.str(MediaR.string.artifact_preview_unavailable)).assertIsDisplayed()
            list.performScrollToIndex(0)
            tag("artifact_sqlite_summary").assertIsDisplayed()
        }
        list.performTouchInput { swipeLeft() }
        text("Next document").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp-mdpi")
    fun touchReturnAndOpenWaitForTheActiveSettledPage() {
        val database = largeDatabase()
        val source = database.previewSource()
        var active by mutableStateOf(false)
        var settled by mutableStateOf(true)
        var pending by mutableStateOf<String?>(database.index.tables.last().key)
        val opened = mutableListOf<String>()
        var consumed = 0
        setThemedContent {
            CompositionLocalProvider(LocalPagerSettled provides settled) {
                ArtifactPreview(
                    source,
                    rememberScrollState(),
                    wide = true,
                    chrome = ViewerPageChrome(),
                    active = active,
                    onOpenSqliteObject = { opened += it.key },
                    returnFocusKey = pending,
                    onReturnFocusConsumed = {
                        consumed++
                        pending = null
                    },
                )
            }
        }
        val first = tag("artifact_sqlite_object_table_0")
        val last = tag("artifact_sqlite_object_table_199")
        tag("artifact_preview_surface").assertWidthIsEqualTo(768.dp)
        first.assertWidthIsEqualTo(704.dp).performClick()
        last.assertDoesNotExist()
        updateAndSettle {
            active = true
            settled = false
        }
        first.performClick()
        last.assertDoesNotExist()
        assertEquals(0, consumed)
        assertTrue(opened.isEmpty())

        updateAndSettle { settled = true }
        last.assertIsDisplayed().assertIsNotFocused().performClick()
        assertEquals(listOf(database.index.tables.last().key), opened)
        assertEquals(1, consumed)

        // A refreshed schema may no longer contain the table that was open.
        updateAndSettle { pending = tableSchema("removed").key }
        last.assertIsDisplayed().assertIsNotFocused()
        assertEquals(2, consumed)
    }

    @Test
    fun keyboardBackFromTableDetailRestoresTheDisposedRowOnce() {
        val database = largeDatabase()
        val source = database.previewSource()
        val overlays = PreviewOverlayStack(createDir = { temporary.newFolder() }, deleteDirs = {})
        var consumed = 0
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            setThemedContent {
                val detail = overlays.sqliteTableOverlay
                if (detail == null) {
                    val pending = overlays.returnFocusFor("db")
                    ArtifactPreview(
                        source,
                        rememberScrollState(),
                        wide = false,
                        chrome = ViewerPageChrome(),
                        onOpenSqliteObject = {
                            overlays.openTable("db", database, it.key, true, false)
                        },
                        returnFocusKey = pending?.key,
                        onReturnFocusConsumed = {
                            consumed++
                            overlays.consumeReturnFocus(checkNotNull(pending))
                        },
                    )
                } else {
                    SqliteTableDetailScreen(
                        detail,
                        wide = false,
                        onBack = { overlays.popSqliteTableOverlay(detail) },
                        readPage = { _, table ->
                            SqliteTableReadResult.Ready(tablePage(table.columns))
                        },
                    )
                }
            }
            val target = database.index.tables[173]
            val row = tag("artifact_sqlite_object_${target.name}")
            val list = tag("artifact_preview_surface")
            row.assertDoesNotExist()
            list.performScrollToKey(target.key)
            row.assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.RequestFocus)
                .assertIsFocused()
            row.performKeyInput { pressKey(Key.Enter) }
            tag("artifact_sqlite_table_detail").assertIsDisplayed()
            text(target.name).assertIsDisplayed()
            row.assertDoesNotExist()
            compose
                .desc(compose.str(R.string.artifact_sqlite_back))
                .performSemanticsAction(SemanticsActions.OnClick)

            row.assertIsDisplayed().assertIsFocused()
            assertNull(overlays.returnFocus)
            list.performScrollToIndex(0)
            tag("artifact_sqlite_summary").assertIsDisplayed()
            list.performScrollToKey(target.key)
            row.assertIsDisplayed()
            assertEquals(1, consumed)
        }
    }

    @Test
    fun tableDetailSortFromTopAndScrolledPositionKeepsViewportAtTop() {
        val rows =
            List(50) { index ->
                listOf(txt("row-${index.toString().padStart(2, '0')}"), num(index.toString()))
            }
        val schemaObject = tableSchema("tall_metrics", col("name"), col("score", "INTEGER"))
        renderTablePage("tall.sqlite", schemaObject, rows)

        compose.awaitTag("artifact_sqlite_header_1")
        compose.text("row-00").assertIsDisplayed()
        compose.text("row-49").assertDoesNotExist()

        // Sort ascending, then descending: row-49 moves to index 0 and viewport stays at the top
        // instead of chasing old row-00 to the bottom of the LazyColumn.
        val scoreHeader = compose.tag("artifact_sqlite_header_1")
        scoreHeader.performClick()
        compose.waitUntilAsserts {
            scoreHeader.assertStateRes(R.string.artifact_table_sorted_ascending)
        }
        scoreHeader.performClick()
        compose.awaitText("row-49")
        compose.text("row-49").assertIsDisplayed()
        compose.text("row-00").assertDoesNotExist()

        // Scroll near the bottom, then clear sort: viewport returns to the top (row-00).
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(45)
        compose.awaitText("row-04")
        compose.text("row-49").assertDoesNotExist()

        scoreHeader.performClick()
        compose.awaitText("row-00")
        compose.text("row-00").assertIsDisplayed()
        compose.text("row-49").assertDoesNotExist()

        // Scroll down again, then filter: viewport returns to the top matching row (row-00).
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(45)
        compose.awaitText("row-45")
        compose.text("row-00").assertDoesNotExist()

        openFind(query = "row-0")
        compose.awaitText("10 / 50")
        compose.text("row-00").assertIsDisplayed()
    }

    @Test
    fun tableDetailFindRestoresTriggerFocusUsingDismissalMode() {
        var mode by mutableStateOf(InputMode.Touch)
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            renderTablePage(
                "focus.sqlite",
                tableSchema("focus_tbl", col("name")),
                rows = listOf(listOf(txt("Alpha")), listOf(txt("Beta"))),
                inputMode = testInputModeManager({ mode }),
            )

            compose.awaitTag("artifact_sqlite_find_button")
            val findButton = compose.tag("artifact_sqlite_find_button")
            for ((opening, returning) in focusReturnModes) {
                compose.runOnIdle { mode = opening }
                if (opening == InputMode.Keyboard) {
                    findButton
                        .performSemanticsAction(SemanticsActions.RequestFocus)
                        .assertIsFocused()
                    findButton.performKeyInput { pressKey(Key.Enter) }
                } else findButton.assertIsNotFocused().performClick()

                compose.awaitTag("artifact_find_input")
                val findInput = compose.tag("artifact_find_input")
                compose.waitUntilAsserts { findInput.assertIsFocused() }
                compose.runOnIdle { mode = returning }
                if (returning == InputMode.Keyboard)
                    findInput.performKeyInput { pressKey(Key.Escape) }
                else closeFind()

                compose.awaitTag("artifact_sqlite_find_button")
                if (returning == InputMode.Keyboard) {
                    compose.waitUntilAsserts { findButton.assertIsFocused() }
                } else {
                    findButton.assertIsNotFocused()
                    compose.runOnIdle { mode = InputMode.Keyboard }
                    findButton.assertIsNotFocused()
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi", fontScale = 2f)
    fun tableDetailHeadersKeepStableAndUniformHeightAt320dp200PercentDark() {
        renderTablePage(
            "narrow.sqlite",
            tableSchema(
                "revenue_metrics",
                col("ID", "INTEGER", primaryKey = true),
                col("Monthly recurring revenue total", "REAL"),
            ),
            rows = listOf(listOf(num("1"), num("200")), listOf(num("2"), num("100"))),
            dark = true,
        )

        compose.awaitTag("artifact_sqlite_find_button")
        compose.tag("artifact_sqlite_schema_button").assertIsDisplayed()
        compose.tag("artifact_sqlite_copy_button").assertIsDisplayed()

        compose.assertStableSortableHeaders("artifact_sqlite_header")

        openFind(barTag = "artifact_find_bar_two_row")
    }
}

internal fun <A : ComponentActivity> AndroidComposeTestRule<*, A>.str(
    @StringRes id: Int,
    vararg args: Any,
): String = activity.getString(id, *args)

internal fun ComposeTestRule.tag(tag: String) = onNodeWithTag(tag)

internal fun ComposeTestRule.text(label: String, substring: Boolean = false) =
    onNodeWithText(label, substring = substring)

internal fun ComposeTestRule.desc(label: String) = onNodeWithContentDescription(label)

internal fun ComposeTestRule.awaitTag(tag: String) =
    waitUntilExactlyOneExists(hasTestTag(tag), 5_000)

internal fun ComposeTestRule.awaitText(label: String) =
    waitUntilExactlyOneExists(hasText(label), 5_000)

internal fun <A : ComponentActivity> AndroidComposeTestRule<*, A>.clipboardText(): String? =
    activity
        .getSystemService(ClipboardManager::class.java)
        ?.primaryClip
        ?.getItemAt(0)
        ?.text
        ?.toString()

internal fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    return layouts.single()
}

internal fun ComposeTestRule.waitUntilAsserts(block: () -> Unit) =
    waitUntil(5_000) {
        runCatching {
                block()
                true
            }
            .getOrDefault(false)
    }

internal fun ComposeTestRule.waitUntilRowOrder(vararg labels: String, timeoutMillis: Long = 5_000) =
    waitUntil(timeoutMillis) {
        runCatching {
                labels
                    .map { onNodeWithText(it).getUnclippedBoundsInRoot().top }
                    .zipWithNext()
                    .all { (first, second) -> first < second }
            }
            .getOrDefault(false)
    }

internal fun <A : ComponentActivity> AndroidComposeTestRule<*, A>.pressBack() = runOnUiThread {
    activity.onBackPressedDispatcher.onBackPressed()
}

internal fun <A : ComponentActivity> AndroidComposeTestRule<*, A>.assertStableSortableHeaders(
    prefix: String,
) {
    val header0 = tag("${prefix}_0")
    val header1 = tag("${prefix}_1")
    val initial0 = header0.getUnclippedBoundsInRoot()
    val initial1 = header1.getUnclippedBoundsInRoot()
    assertTrue("Expected >= 48dp header height, got ${initial0.height}", initial0.height >= 48.dp)
    assertEquals(initial1.height, initial0.height)

    header1.performClick()
    waitUntilAsserts {
        header1.assert(hasStateDescription(str(R.string.artifact_table_sorted_ascending)))
    }
    val sorted1 = header1.getUnclippedBoundsInRoot()
    assertEquals(initial1.width, sorted1.width)
    assertEquals(initial1.height, sorted1.height)
    assertEquals(sorted1.height, header0.getUnclippedBoundsInRoot().height)
}
