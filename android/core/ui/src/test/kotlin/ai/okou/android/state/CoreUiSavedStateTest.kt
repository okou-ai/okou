package ai.okou.android.state

import ai.okou.android.DirectoryReturnFocus
import androidx.compose.runtime.MutableState
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CoreUiSavedStateTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun settingsFlagAndChoiceFocusSurviveStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var flag: MutableState<Boolean>
        lateinit var choiceFocus: MutableState<String?>
        restoration.setContent {
            flag = rememberSettingsFlag()
            choiceFocus = rememberSettingsChoiceFocus()
        }

        compose.runOnIdle {
            assertFalse(flag.value)
            assertNull(choiceFocus.value)
            flag.value = true
            choiceFocus.value = "model-a"
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertTrue(flag.value)
            assertEquals("model-a", choiceFocus.value)
        }
    }

    @Test
    fun directoryOpeningRowSurvivesStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var openingRow: MutableState<DirectoryOpeningRow?>
        restoration.setContent { openingRow = rememberDirectoryOpeningRow("scope-a") }

        compose.runOnIdle { openingRow.value = DirectoryOpeningRow(index = 4, offset = 18) }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(DirectoryOpeningRow(index = 4, offset = 18), openingRow.value)
        }
    }

    @Test
    fun directoryReturnFocusRestoresPendingRequestWithinLengthLimit() {
        val restoration = StateRestorationTester(compose)
        var restoredKey: String? = null
        var restoredMode: InputMode? = null
        var restoredIndex: Int? = null
        var restoredOffset: Int? = null
        lateinit var focus: DirectoryReturnFocus
        restoration.setContent {
            focus = rememberDirectoryReturnFocus("scope-a")
            restoredKey = focus.pending?.rowKey
            restoredMode = focus.pending?.inputMode
            restoredIndex = focus.pending?.previousIndex
            restoredOffset = focus.pending?.rowOffset
        }

        compose.runOnIdle {
            focus.returningFrom(
                rowKey = "row-42",
                inputMode = InputMode.Keyboard,
                keyboardOnly = false,
                previousIndex = 7,
                rowOffset = 12,
            )
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals("row-42", restoredKey)
            assertEquals(InputMode.Keyboard, restoredMode)
            assertEquals(7, restoredIndex)
            assertEquals(12, restoredOffset)
        }
    }

    @Test
    fun directoryReturnFocusDropsOversizedRowKeysOnSave() {
        val restoration = StateRestorationTester(compose)
        lateinit var focus: DirectoryReturnFocus
        restoration.setContent { focus = rememberDirectoryReturnFocus("scope-a") }

        compose.runOnIdle {
            focus.returningFrom(
                rowKey = "x".repeat(MAX_SAVED_SEARCH_QUERY_CHARS + 1),
                inputMode = InputMode.Touch,
                keyboardOnly = false,
            )
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertNull(focus.pending) }
    }

    @Test
    fun savedRecordDropsNullFieldsAndPreservesNonNullEntries() {
        val record =
            savedRecord(
                "present" to "value",
                "absent" to null,
                "count" to 3,
                "flag" to false,
            )
        assertEquals(mapOf("present" to "value", "count" to 3, "flag" to false), record)
    }
}
