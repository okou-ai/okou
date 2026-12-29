@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.SqliteTableOverlay as Overlay
import ai.okou.android.feature.artifacts.R
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.*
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

    private fun txt(value: String) = SqliteCellValue.Text(value)

    private fun tablePage(
        columns: List<SqliteColumn>,
        rows: List<List<SqliteCellValue>> = emptyList(),
        truncatedRows: Boolean = false,
        truncatedColumns: Boolean = false,
    ) = SqliteTablePage(columns, rows, truncatedRows, truncatedColumns)

    private fun sampleOverlay(
        file: File,
        schemaObject: SqliteSchemaObject,
        canExport: Boolean = true,
        initiallyExpanded: Boolean = false,
    ) = Overlay("artifact-1", file, schemaObject, canExport, initiallyExpanded = initiallyExpanded)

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
