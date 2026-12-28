package ai.okou.android.foryou

import ai.okou.android.state.SavedStatePolicy
import ai.okou.android.state.rememberSavedInt
import ai.okou.android.state.rememberSavedNullableEnum
import ai.okou.android.state.verifySavedState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ForYouPageStateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun cardsComposedDuringUncommittedSwipesDoNotFillSavedState() {
        var neighbors by mutableStateOf(1..240)
        lateinit var pages: ForYouPageState
        compose.setContent {
            pages = rememberForYouPageState()
            SideEffect { pages.open("selected") }
            pages.cardPositions.Content("selected") { rememberScrollState() }
            // Batch the adjacent pages that would be composed and discarded across deck refreshes.
            for (page in neighbors) {
                val id = "00000000-0000-4000-8000-${page.toString().padStart(12, '0')}"
                key(id) {
                    pages.cardPositions.Content(id) {
                        rememberScrollState()
                        rememberSavedNullableEnum<ForYouFocusReturn>()
                    }
                }
            }
        }
        compose.runOnIdle { neighbors = IntRange.EMPTY }
        compose.runOnIdle {
            assertEquals("selected", pages.lastCardId)
            verifySavedState(compose.activity)
        }
    }

    @Test
    fun forYouPageStateKeepsCardAndEditorStateSeparateAndBoundsEviction() {
        val restoration = StateRestorationTester(compose)
        var cardId by mutableStateOf("card-1")
        var showPrecomposed by mutableStateOf(true)
        lateinit var pages: ForYouPageState
        val cardFocus = mutableMapOf<String, MutableState<ForYouFocusReturn?>>()
        val editorCounts = mutableMapOf<String, MutableIntState>()
        restoration.setContent {
            pages = rememberForYouPageState()
            pages.cardPositions.Content(cardId) {
                val focus = rememberSavedNullableEnum<ForYouFocusReturn>()
                SideEffect { cardFocus[cardId] = focus }
            }
            pages.editorState.Content(cardId) {
                val count = rememberSavedInt()
                SideEffect { editorCounts[cardId] = count }
            }
            if (showPrecomposed) {
                pages.cardPositions.Content("precomposed") {
                    val focus = rememberSavedNullableEnum<ForYouFocusReturn>()
                    SideEffect { cardFocus["precomposed"] = focus }
                }
            }
        }

        compose.runOnIdle {
            pages.open("card-1")
            cardFocus.getValue("card-1").value = ForYouFocusReturn.Source
            editorCounts.getValue("card-1").intValue = 11
            cardFocus.getValue("precomposed").value = ForYouFocusReturn.Direction
            showPrecomposed = false
        }
        compose.runOnIdle {
            assertEquals("card-1", pages.lastCardId)
            cardId = "card-2"
        }
        compose.runOnIdle {
            pages.open("card-2")
            cardFocus.getValue("card-2").value = ForYouFocusReturn.Feedback
            editorCounts.getValue("card-2").intValue = 22
            for (index in 3..(SavedStatePolicy.FOR_YOU_CARD_STATES + 1)) {
                pages.open("card-$index")
            }
            verifySavedState(compose.activity)
        }

        restoration.emulateSavedInstanceStateRestore()

        val lastExpected = "card-${SavedStatePolicy.FOR_YOU_CARD_STATES + 1}"
        compose.runOnIdle {
            assertEquals(lastExpected, pages.lastCardId)
            assertEquals(ForYouFocusReturn.Feedback, cardFocus.getValue("card-2").value)
            assertEquals(22, editorCounts.getValue("card-2").intValue)
            cardId = "card-1"
        }
        compose.runOnIdle {
            assertNull(cardFocus.getValue("card-1").value)
            assertEquals(0, editorCounts.getValue("card-1").intValue)
            cardId = "precomposed"
        }
        compose.runOnIdle { assertNull(cardFocus.getValue("precomposed").value) }
    }
}
