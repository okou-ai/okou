package ai.okou.android.settings

import ai.okou.android.CommittedSearchInput
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.OkouTheme
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

internal class OpenSourceLicensesPageTest : SettingsLayoutFixture() {
    @Test
    fun failedCatalogReadKeepsSearchDisabledInPlace() {
        val result = mutableStateOf<Result<OpenSourceLicenseCatalog>?>(null)
        val visit =
            OpenSourceLicensesVisit(
                mutableStateOf(null),
                result,
                CommittedSearchInput(),
                LazyListState(),
                DirectoryReturnFocus(),
            )
        compose.setContent { OkouTheme { OpenSourceLicensesList(visit) {} } }
        val search = desc("Search licenses")
        val before = search.assertIsNotEnabled().getUnclippedBoundsInRoot()
        compose.runOnIdle { result.value = Result.failure(IOException("Unreadable catalog")) }
        text("Couldn’t read the bundled licenses").assertIsDisplayed()
        assertEquals(before, search.assertIsNotEnabled().getUnclippedBoundsInRoot())
        text("No matching licenses").assertDoesNotExist()
    }
}
