package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class EqualWidthTabsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun arrowsFollowVisualOrderAndWrapWhenLayoutDirectionChanges() =
        compose.withKeyboardInput(recreate = true) {
            // With only two tabs, both arrow keys always reach the same neighbor.
            val labels = listOf("One", "Two", "Three")
            val selected = mutableIntStateOf(0)
            val direction = mutableStateOf(LayoutDirection.Ltr)
            compose.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                    OkouTheme {
                        EqualWidthTabs(labels, onSelect = { selected.intValue = it }) {
                            width,
                            scroll,
                            tabModifier ->
                            PrimaryScrollableTabRow(
                                selectedTabIndex = selected.intValue,
                                scrollState = scroll,
                                edgePadding = 0.dp,
                                minTabWidth = width,
                            ) {
                                labels.forEachIndexed { index, label ->
                                    Tab(
                                        selected = selected.intValue == index,
                                        onClick = { selected.intValue = index },
                                        modifier = tabModifier(index),
                                        text = { Text(label) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            fun press(label: String, key: Key) {
                compose.onNodeWithText(label).assertIsSelected().assertIsFocused().performKeyInput {
                    pressKey(key)
                }
            }
            compose.onNodeWithText("One").performSemanticsAction(SemanticsActions.RequestFocus)
            press("One", Key.DirectionLeft)
            press("Three", Key.DirectionRight)
            compose.runOnIdle { direction.value = LayoutDirection.Rtl }
            press("One", Key.DirectionRight)
            press("Three", Key.DirectionRight)
            press("Two", Key.DirectionLeft)
            compose.onNodeWithText("Three").assertIsSelected().assertIsFocused()
        }
}
