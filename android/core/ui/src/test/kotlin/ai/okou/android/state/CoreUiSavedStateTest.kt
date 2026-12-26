package ai.okou.android.state

import ai.okou.android.CoreUiContentFixture
import ai.okou.android.DirectoryReturnFocus
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.junit4.StateRestorationTester
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private enum class SampleSavedChoice {
    First,
    Second,
}

@Config(sdk = [35])
class CoreUiSavedStateTest : CoreUiContentFixture() {

    @Test
    fun scalarPrimitivesRestoreAcrossRecreation() {
        val restoration = StateRestorationTester(compose)
        var initCalls = 0
        lateinit var flag: MutableState<Boolean>
        lateinit var nullableFlag: MutableState<Boolean?>
        lateinit var count: MutableIntState
        lateinit var drawn: MutableIntState
        lateinit var position: MutableLongState
        lateinit var speed: MutableFloatState
        restoration.setContent {
            flag = rememberSavedBoolean()
            nullableFlag = rememberSavedNullableBoolean()
            count = rememberSavedInt(2)
            drawn = rememberSavedInt {
                initCalls += 1
                17
            }
            position = rememberSavedLong()
            speed = rememberSavedFloat(1f)
        }

        compose.runOnIdle {
            assertFalse(flag.value)
            assertNull(nullableFlag.value)
            assertEquals(2, count.intValue)
            assertEquals(17, drawn.intValue)
            assertEquals(1, initCalls)
            assertEquals(0L, position.longValue)
            assertEquals(1f, speed.floatValue, 0f)
            flag.value = true
            nullableFlag.value = false
            count.intValue = 9
            position.longValue = 4_200L
            speed.floatValue = 1.5f
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertTrue(flag.value)
            assertEquals(false, nullableFlag.value)
            assertEquals(9, count.intValue)
            assertEquals(17, drawn.intValue)
            assertEquals(1, initCalls)
            assertEquals(4_200L, position.longValue)
            assertEquals(1.5f, speed.floatValue, 0f)
            nullableFlag.value = null
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertNull(nullableFlag.value) }
    }

    @Test
    fun nullDefaultsOmitBundleEntriesWhenUnset() {
        val restoration = StateRestorationTester(compose)
        val savedValues = mutableListOf<Any?>()
        restoration.setContent {
            TransformSavedState(
                transform = { value ->
                    savedValues.add(value)
                    value
                },
            ) {
                val emptyKey = rememberSavedKey()
                val emptyEnum = rememberSavedNullableEnum<SampleSavedChoice>()
                assertNull(emptyKey.value)
                assertNull(emptyEnum.value)
            }
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertEquals(listOf(null, null), savedValues) }
    }

    @Test
    fun enumPrimitivesRestoreValuesPreserveClearedNullAndFallbackOnUnknownNames() {
        val restoration = StateRestorationTester(compose)
        var tamper = false
        lateinit var required: MutableState<SampleSavedChoice>
        lateinit var optional: MutableState<SampleSavedChoice?>
        restoration.setContent {
            TransformSavedState(transform = { value -> if (tamper) "Removed" else value }) {
                required = rememberSavedEnum(SampleSavedChoice.First)
                optional = rememberSavedNullableEnum(SampleSavedChoice.First)
            }
        }

        compose.runOnIdle {
            assertEquals(SampleSavedChoice.First, required.value)
            assertEquals(SampleSavedChoice.First, optional.value)
            required.value = SampleSavedChoice.Second
            optional.value = null
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(SampleSavedChoice.Second, required.value)
            assertNull(optional.value)
            optional.value = SampleSavedChoice.Second
            tamper = true
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(SampleSavedChoice.First, required.value)
            assertNull(optional.value)
        }
    }

    @Test
    fun savedKeyBoundsInitialSaveAndRestorePreservesClearedNullAndResetsOnKeyChange() {
        val restoration = StateRestorationTester(compose)
        var scope by mutableStateOf("scope-1")
        var tamper = false
        lateinit var savedKey: MutableState<String?>
        lateinit var oversizedInitial: MutableState<String?>
        restoration.setContent {
            TransformSavedState(transform = { value -> if (tamper) "1234567" else value }) {
                savedKey = key(scope) { rememberSavedKey(initial = "init", maxChars = 6) }
                oversizedInitial = rememberSavedKey(initial = "1234567", maxChars = 6)
            }
        }

        compose.runOnIdle {
            assertEquals("init", savedKey.value)
            assertNull(oversizedInitial.value)
            savedKey.value = null
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertNull(savedKey.value)
            savedKey.value = "abcdef"
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals("abcdef", savedKey.value)
            savedKey.value = "abcdefg"
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertNull(savedKey.value)
            savedKey.value = "ok"
            tamper = true
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertNull(savedKey.value)
            tamper = false
            savedKey.value = "kept"
            scope = "scope-2"
        }

        compose.runOnIdle { assertEquals("init", savedKey.value) }
    }

    @Test
    fun savedKeyRejectsNegativeMaxChars() {
        assertThrows(IllegalArgumentException::class.java) {
            compose.setContent { assertNull(rememberSavedKey(maxChars = -1).value) }
        }
    }

    @Test
    fun pageStateHolderRestoresAndEvictsPageState() {
        var page by mutableStateOf("first")
        lateinit var holder: SaveableStateHolder
        lateinit var firstFlag: MutableState<Boolean>
        compose.setContent {
            holder = rememberPageStateHolder()
            holder.SaveableStateProvider(page) {
                val flag = rememberSavedBoolean()
                if (page == "first") firstFlag = flag
            }
        }

        compose.runOnIdle {
            firstFlag.value = true
            page = "second"
        }
        compose.runOnIdle { page = "first" }
        compose.runOnIdle {
            assertTrue(firstFlag.value)
            page = "second"
        }
        compose.runOnIdle {
            holder.removeState("first")
            page = "first"
        }
        compose.runOnIdle { assertFalse(firstFlag.value) }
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
            val rowKey = "x".repeat(MAX_SAVED_SEARCH_QUERY_CHARS + 1)
            focus.returningFrom(rowKey = rowKey, inputMode = InputMode.Touch, keyboardOnly = false)
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertNull(focus.pending) }
    }

    @Test
    fun savedRecordDropsNullFieldsAndPreservesNonNullEntries() {
        val record =
            savedRecord("present" to "value", "absent" to null, "count" to 3, "flag" to false)
        assertEquals(mapOf("present" to "value", "count" to 3, "flag" to false), record)
    }

    @Test
    fun recentPageStateRestoresOpenedPagesRefreshesRecencyAndEvictsOldest() {
        val restoration = StateRestorationTester(compose)
        var page by mutableStateOf("first")
        lateinit var pages: RecentPageState
        val counts = mutableMapOf<String, MutableIntState>()
        restoration.setContent {
            pages = rememberRecentPageState(limit = 2)
            pages.Content(page) {
                val count = rememberSavedInt()
                SideEffect { counts[page] = count }
            }
        }

        compose.runOnIdle {
            assertNull(pages.lastId)
            assertEquals(emptyList<String>(), pages.open("first"))
            counts.getValue("first").intValue = 1
            page = "second"
        }
        compose.runOnIdle {
            assertEquals(emptyList<String>(), pages.open("second"))
            counts.getValue("second").intValue = 2
            // Reopening refreshes recency so "second" is evicted before "first".
            assertEquals(emptyList<String>(), pages.open("first"))
            page = "first"
        }
        compose.runOnIdle {
            assertEquals(1, counts.getValue("first").intValue)
            assertEquals("first", pages.lastId)
            assertEquals(listOf("second"), pages.open("third"))
            page = "third"
        }
        compose.runOnIdle {
            counts.getValue("third").intValue = 3
            assertEquals("third", pages.lastId)
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals("third", pages.lastId)
            assertEquals(3, counts.getValue("third").intValue)
            page = "first"
        }
        compose.runOnIdle {
            assertEquals(1, counts.getValue("first").intValue)
            page = "second"
        }
        compose.runOnIdle {
            assertEquals(0, counts.getValue("second").intValue)
            pages.remove("first")
            page = "first"
        }
        compose.runOnIdle { assertEquals(0, counts.getValue("first").intValue) }
    }

    @Test
    fun recentPageStateSaveOnlyOpenedIgnoresPrecomposedPagesUntilOpened() {
        val restoration = StateRestorationTester(compose)
        var showPrecomposed by mutableStateOf(true)
        lateinit var pages: RecentPageState
        val counts = mutableMapOf<String, MutableIntState>()
        restoration.setContent {
            pages = rememberRecentPageState(limit = 2, saveOnlyOpened = true)
            pages.Content("opened") {
                val count = rememberSavedInt()
                SideEffect { counts["opened"] = count }
            }
            if (showPrecomposed) {
                pages.Content("precomposed") {
                    val count = rememberSavedInt()
                    SideEffect { counts["precomposed"] = count }
                }
            }
        }

        compose.runOnIdle {
            pages.open("opened")
            counts.getValue("opened").intValue = 7
            counts.getValue("precomposed").intValue = 99
            showPrecomposed = false
        }
        compose.runOnIdle { assertEquals("opened", pages.lastId) }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals("opened", pages.lastId)
            assertEquals(7, counts.getValue("opened").intValue)
            showPrecomposed = true
        }
        compose.runOnIdle {
            assertEquals(0, counts.getValue("precomposed").intValue)
            counts.getValue("precomposed").intValue = 42
            pages.open("precomposed")
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals("precomposed", pages.lastId)
            assertEquals(7, counts.getValue("opened").intValue)
            assertEquals(42, counts.getValue("precomposed").intValue)
        }
    }

    @Test
    fun siblingRecentPageStatesRestoreIndependentlyAfterInPlacePageSwitch() {
        val restoration = StateRestorationTester(compose)
        var page by mutableStateOf("first")
        lateinit var firstPages: RecentPageState
        lateinit var secondPages: RecentPageState
        val firstCounts = mutableMapOf<String, MutableIntState>()
        val secondCounts = mutableMapOf<String, MutableIntState>()
        restoration.setContent {
            firstPages = rememberRecentPageState(limit = 2, saveOnlyOpened = true)
            secondPages = rememberRecentPageState(limit = 2)
            firstPages.Content(page) {
                val count = rememberSavedInt()
                SideEffect { firstCounts[page] = count }
            }
            secondPages.Content(page) {
                val count = rememberSavedInt()
                SideEffect { secondCounts[page] = count }
            }
        }

        compose.runOnIdle {
            firstPages.open("first")
            secondPages.open("first")
            firstCounts.getValue("first").intValue = 1
            secondCounts.getValue("first").intValue = 10
            page = "second"
        }
        compose.runOnIdle {
            firstPages.open("second")
            secondPages.open("second")
            firstCounts.getValue("second").intValue = 2
            secondCounts.getValue("second").intValue = 20
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals("second", firstPages.lastId)
            assertEquals("second", secondPages.lastId)
            assertEquals(2, firstCounts.getValue("second").intValue)
            assertEquals(20, secondCounts.getValue("second").intValue)
            page = "first"
        }
        compose.runOnIdle {
            assertEquals(1, firstCounts.getValue("first").intValue)
            assertEquals(10, secondCounts.getValue("first").intValue)
        }
    }

    @Test
    fun recentPageStateRejectsNonPositiveLimit() {
        assertThrows(IllegalArgumentException::class.java) {
            compose.setContent { rememberRecentPageState(limit = 0) }
        }
    }
}
