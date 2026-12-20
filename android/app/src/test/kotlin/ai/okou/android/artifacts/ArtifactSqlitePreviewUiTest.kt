package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.LocalFilePreviewItem
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.LocalFileViewer
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.runWithManualClock
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class ArtifactSqlitePreviewUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun createSqliteFile(name: String, vararg statements: String): File {
        val file = File(temporary.newFolder(), name)
        BundledSQLiteDriver().open(file.path).use { connection ->
            for (sql in statements) {
                connection.execSQL(sql)
            }
        }
        return file
    }

    private fun createZipFile(name: String, entries: List<Pair<String, ByteArray>>): File {
        val file = File(temporary.newFolder(), name)
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((entryName, bytes) in entries) {
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun localFileViewerRendersSqliteOverviewAndOpensTableDetailOverlay() {
        val db =
            createSqliteFile(
                "local.sqlite",
                "CREATE TABLE tasks (id INTEGER PRIMARY KEY, title TEXT)",
                "INSERT INTO tasks VALUES (1, 'Ship preview')",
            )
        val item =
            LocalFilePreviewItem(
                accessKey = "local-sql-1",
                kind = LocalFilePreviewKind.Database,
                filename = db.name,
                contentType = "application/vnd.sqlite3",
                size = db.length(),
                file = LocalFileState.Ready(db),
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    LocalFileViewer(item = item, wide = false, onBack = {})
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_object_tasks"), 5_000)
        compose.onNodeWithTag("artifact_sqlite_object_tasks").performClick()

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_table_header"), 5_000)
        compose.onNodeWithText("Ship preview").assertIsDisplayed()

        compose
            .onNodeWithContentDescription(
                compose.activity.getString(
                    ai.okou.android.feature.artifacts.R.string.artifact_sqlite_back,
                ),
            )
            .performClick()

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_object_tasks"), 5_000)
    }

    @Test
    fun localFileViewerDemotesNonSqliteDbToUnsupportedFallback() {
        val fakeDb = File(temporary.newFolder(), "legacy.db").apply { writeText("plain text file") }
        val item =
            LocalFilePreviewItem(
                accessKey = "local-sql-2",
                kind = LocalFilePreviewKind.Database,
                filename = fakeDb.name,
                contentType = "application/octet-stream",
                size = fakeDb.length(),
                file = LocalFileState.Ready(fakeDb),
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    LocalFileViewer(item = item, wide = false, onBack = {})
                }
            }
        }

        compose.waitUntilExactlyOneExists(
            hasText(compose.activity.getString(MediaR.string.artifact_preview_unsupported)),
            5_000,
        )
        compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed().performClick()
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        assertEquals(Intent.ACTION_VIEW, checkNotNull(launched).action)
        assertEquals("application/octet-stream", checkNotNull(launched).type)
    }

    @Test
    fun localZipViewerPreviewsSqliteEntryAndDrillsIntoTableDetail() {
        val db =
            createSqliteFile(
                "inside.sqlite",
                "CREATE TABLE notes (id INTEGER PRIMARY KEY, body TEXT)",
                "INSERT INTO notes VALUES (1, 'From archive')",
            )
        val zip = createZipFile("bundle.zip", listOf("db/inside.sqlite" to db.readBytes()))
        val item =
            LocalFilePreviewItem(
                accessKey = "local-zip-sql-1",
                kind = LocalFilePreviewKind.Zip,
                filename = zip.name,
                contentType = "application/zip",
                size = zip.length(),
                file = LocalFileState.Ready(zip),
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    LocalFileViewer(item = item, wide = false, onBack = {})
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText("inside.sqlite"), 5_000)
        compose.onNodeWithText("inside.sqlite").performClick()

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_object_notes"), 5_000)
        compose.onNodeWithTag("artifact_sqlite_object_notes").performClick()

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_table_header"), 5_000)
        compose.onNodeWithText("From archive").assertIsDisplayed()

        val back =
            compose.activity.getString(
                ai.okou.android.feature.artifacts.R.string.artifact_sqlite_back,
            )
        compose.runWithManualClock {
            compose.onNodeWithContentDescription(back).performClick()
            val title = hasTestTag("artifact_preview_title") and hasText("inside.sqlite")
            compose.mainClock.advanceTimeUntil(1_000) {
                compose.onAllNodes(title).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("artifact_sqlite_object_notes").assertExists()
        }
    }

    @Test
    fun localFileViewerSqliteTableDetailFiltersAndSortsRows() {
        val db =
            createSqliteFile(
                "sortable.sqlite",
                "CREATE TABLE metrics (name TEXT, value INTEGER)",
                "INSERT INTO metrics VALUES ('Gamma', 30)",
                "INSERT INTO metrics VALUES ('Alpha', 5)",
                "INSERT INTO metrics VALUES ('Beta', 12)",
            )
        val item =
            LocalFilePreviewItem(
                accessKey = "local-sql-sort-1",
                kind = LocalFilePreviewKind.Database,
                filename = db.name,
                contentType = "application/vnd.sqlite3",
                size = db.length(),
                file = LocalFileState.Ready(db),
            )

        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    LocalFileViewer(item = item, wide = false, onBack = {})
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_object_metrics"), 5_000)
        compose.onNodeWithTag("artifact_sqlite_object_metrics").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_sqlite_find_button"), 5_000)

        // Sort ascending by value (Alpha 5 < Beta 12 < Gamma 30).
        compose.onNodeWithTag("artifact_sqlite_header_1").performClick()
        compose.waitUntil(5_000) {
            val alphaTop = compose.onNodeWithText("Alpha").getUnclippedBoundsInRoot().top
            val betaTop = compose.onNodeWithText("Beta").getUnclippedBoundsInRoot().top
            val gammaTop = compose.onNodeWithText("Gamma").getUnclippedBoundsInRoot().top
            alphaTop < betaTop && betaTop < gammaTop
        }

        // Open Find and filter for "al" (matches Alpha; Beta and Gamma hidden).
        compose.onNodeWithTag("artifact_sqlite_find_button").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("al")
        compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)
        compose.onNodeWithText("Alpha").assertIsDisplayed()
        compose.onNodeWithText("Beta").assertDoesNotExist()
    }
}
