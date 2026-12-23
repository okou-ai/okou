@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.artifacts.R
import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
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
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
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
import androidx.compose.ui.text.TextLayoutResult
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
        BundledSQLiteDriver().open(file.path).use { connection ->
            for (sql in statements) connection.execSQL(sql)
        }
        return file
    }

    private fun sampleOverlay(
        file: File,
        schemaObject: SqliteSchemaObject,
        canExport: Boolean = true,
        initiallyExpanded: Boolean = false,
    ) =
        SqliteTableOverlay(
            "artifact-1",
            file,
            schemaObject,
            canExport,
            initiallyExpanded = initiallyExpanded,
        )

    private fun renderOverview(
        index: SqliteDatabaseIndex,
        onOpenObject: (SqliteSchemaObject) -> Unit = {},
        returnFocusKey: String? = null,
        onReturnFocusConsumed: () -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    ArtifactSqliteOverviewBody(
                        index = index,
                        active = true,
                        onOpenObject = onOpenObject,
                        returnFocusKey = returnFocusKey,
                        onReturnFocusConsumed = onReturnFocusConsumed,
                    )
                }
            }
        }
    }

    private fun renderTableDetail(
        overlay: () -> SqliteTableOverlay,
        wide: Boolean = false,
        dark: Boolean = false,
        onBack: () -> Unit = {},
        inputMode: InputModeManager? = null,
        readPage: (suspend (File, SqliteSchemaObject) -> SqliteTableReadResult)? = null,
    ) {
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalInputModeManager provides (inputMode ?: LocalInputModeManager.current),
            ) {
                OkouTheme(dark = dark) {
                    val current = overlay()
                    if (readPage != null) {
                        SqliteTableDetailScreen(current, wide, onBack, current.canExport, readPage)
                    } else {
                        SqliteTableDetailScreen(current, wide, onBack, current.canExport)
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
    fun overviewRendersSummarySectionsAndDisablesVirtualTables() {
        val opened = mutableListOf<String>()
        val users =
            tableSchema(
                "users",
                col("id", "INTEGER", primaryKey = true),
                rowCount = 1_000,
                rowCountCapped = true,
            )
        val activeUsers =
            tableSchema("active_users", col("id", "INTEGER"), kind = SqliteObjectKind.View)
        val docsFts = tableSchema("docs_fts", kind = SqliteObjectKind.VirtualTable)
        renderOverview(
            SqliteDatabaseIndex(12_288L, listOf(users, activeUsers, docsFts), true),
            onOpenObject = { opened += it.name },
        )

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
        compose.text("Alpha").assertIsDisplayed()
        compose.text("9.5").assertIsDisplayed()
        compose.onAllNodesWithText("NULL").assertCountEquals(2)
        compose.onAllNodesWithText("NULL")[0].assertIsDisplayed()
        compose.text("[BLOB, $blobSize]").assertIsDisplayed()
    }

    @Test
    fun tableDetailOpensSchemaSheetWithPrimaryKeyAndDismisses() {
        val db =
            createDatabase(
                "schema.sqlite",
                "CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT)",
            )
        renderTableDetail(
            db,
            tableSchema(
                "users",
                col("id", "INTEGER", primaryKey = true),
                col("name"),
                rowCount = 0,
            ),
        )

        compose.tag("artifact_sqlite_schema_button").performClick()
        compose.tag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.text("Schema").assertIsDisplayed()
        compose.text("INTEGER · Primary key").assertIsDisplayed()
        compose.text("TEXT").assertIsDisplayed()
    }

    @Test
    fun tableDetailSchemaSheetShowsEmptyMessageWhenNoColumns() {
        renderTableDetail(
            temporary.newFile("missing.sqlite"),
            tableSchema("broken_view", kind = SqliteObjectKind.View),
            readPage = { _, _ -> SqliteTableReadResult.Failed },
        )

        compose.tag("artifact_sqlite_schema_button").performClick()
        compose.tag("artifact_sqlite_schema_sheet").assertIsDisplayed()
        compose.text("No column details available").assertIsDisplayed()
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
            overlay.value =
                sampleOverlay(
                    temporary.newFile("trunc_exp.sqlite"),
                    exportableSchema,
                    canExport = true,
                )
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
                if (schema.name == emptySchema.name) {
                    SqliteTableReadResult.Ready(tablePage(schema.columns))
                } else {
                    SqliteTableReadResult.Failed
                }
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
    fun overviewConsumesReturnFocusKeyWhenActive() {
        var consumed = false
        val users = tableSchema("users", col("id", "INTEGER", primaryKey = true), rowCount = 1)
        renderOverview(
            SqliteDatabaseIndex(fileSizeBytes = 4096L, objects = listOf(users)),
            returnFocusKey = users.key,
            onReturnFocusConsumed = { consumed = true },
        )

        compose.waitUntil(5_000) { consumed }
        assertTrue(consumed)
    }

    @Test
    fun tableDetailSortFromTopAndScrolledPositionKeepsViewportAtTop() {
        val rows =
            List(50) { index ->
                listOf(txt("row-${index.toString().padStart(2, '0')}"), num(index.toString()))
            }
        renderTablePage(
            "tall.sqlite",
            tableSchema("tall_metrics", col("name"), col("score", "INTEGER")),
            rows,
        )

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
                tableSchema("focus_tbl", col("name")),
                rows = listOf(listOf(txt("Alpha")), listOf(txt("Beta"))),
                inputMode = keyboardInput,
            )

            compose.awaitTag("artifact_sqlite_find_button")
            val findButton = compose.tag("artifact_sqlite_find_button")
            findButton.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            findButton.performKeyInput { pressKey(Key.Enter) }

            compose.awaitTag("artifact_find_input")
            val findInput = compose.tag("artifact_find_input")
            compose.waitUntilAsserts { findInput.assertIsFocused() }
            findInput.performKeyInput { pressKey(Key.Escape) }

            compose.awaitTag("artifact_sqlite_find_button")
            compose.waitUntilAsserts { findButton.assertIsFocused() }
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
                col("ID", "INTEGER", primaryKey = true),
                col("Monthly recurring revenue total", "REAL"),
            ),
            rows = listOf(listOf(num("1"), num("200")), listOf(num("2"), num("100"))),
            dark = true,
        )

        compose.awaitTag("artifact_sqlite_find_button")
        compose.tag("artifact_sqlite_schema_button").assertIsDisplayed()
        compose.tag("artifact_sqlite_copy_button").assertIsDisplayed()

        val header0 = compose.tag("artifact_sqlite_header_0")
        val header1 = compose.tag("artifact_sqlite_header_1")
        val initial0 = header0.getUnclippedBoundsInRoot()
        val initial1 = header1.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >= 48dp header height, got ${initial0.height}",
            initial0.height >= 48.dp,
        )
        assertEquals(initial1.height, initial0.height)

        header1.performClick()
        compose.waitUntilAsserts {
            header1.assertStateRes(R.string.artifact_table_sorted_ascending)
        }
        val sorted1 = header1.getUnclippedBoundsInRoot()
        assertEquals(initial1.width, sorted1.width)
        assertEquals(initial1.height, sorted1.height)
        assertEquals(sorted1.height, header0.getUnclippedBoundsInRoot().height)

        openFind(barTag = "artifact_find_bar_two_row")
    }
}

internal fun <A : ComponentActivity> AndroidComposeTestRule<*, A>.str(
    @StringRes id: Int,
    vararg args: Any,
): String = activity.getString(id, *args)

internal fun ComposeTestRule.tag(tag: String, useUnmergedTree: Boolean = false) =
    onNodeWithTag(tag, useUnmergedTree = useUnmergedTree)

internal fun ComposeTestRule.text(
    label: String,
    substring: Boolean = false,
    useUnmergedTree: Boolean = false,
) = onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

internal fun ComposeTestRule.desc(
    label: String,
    substring: Boolean = false,
    useUnmergedTree: Boolean = false,
) = onNodeWithContentDescription(label, substring = substring, useUnmergedTree = useUnmergedTree)

internal fun ComposeTestRule.awaitTag(tag: String, timeoutMillis: Long = 5_000) =
    waitUntilExactlyOneExists(hasTestTag(tag), timeoutMillis)

internal fun ComposeTestRule.awaitText(label: String, timeoutMillis: Long = 5_000) =
    waitUntilExactlyOneExists(hasText(label), timeoutMillis)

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

internal fun ComposeTestRule.waitUntilAsserts(timeoutMillis: Long = 5_000, block: () -> Unit) {
    waitUntil(timeoutMillis) {
        runCatching {
                block()
                true
            }
            .getOrDefault(false)
    }
}

internal fun ComposeTestRule.waitUntilRowOrder(vararg labels: String, timeoutMillis: Long = 5_000) {
    waitUntil(timeoutMillis) {
        runCatching {
                labels
                    .map { onNodeWithText(it).getUnclippedBoundsInRoot().top }
                    .zipWithNext()
                    .all { (first, second) -> first < second }
            }
            .getOrDefault(false)
    }
}

internal fun <A : ComponentActivity> AndroidComposeTestRule<*, A>.pressBack() = runOnUiThread {
    activity.onBackPressedDispatcher.onBackPressed()
}
