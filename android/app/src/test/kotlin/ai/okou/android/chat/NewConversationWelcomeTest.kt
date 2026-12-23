package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.auth.LocalWorkspaceAccount
import ai.okou.android.auth.NativeAccount
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
internal class NewConversationWelcomeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theGreetingUsesTheFirstNameWhenTheAccountHasOne() {
        show(NativeAccount("user", "mia@example.test", "Mia Chen", firstName = "Mia"))
        assertOneGreeting(
            compose.activity.resources.getStringArray(R.array.conversation_taglines_named).map {
                String.format(it, "Mia")
            },
        )
    }

    @Test
    fun theGreetingDoesWithoutANameInsteadOfLeavingAGap() {
        show(NativeAccount("user", "mia@example.test", firstName = " "))
        assertOneGreeting(
            compose.activity.resources.getStringArray(R.array.conversation_taglines).toList(),
        )
    }

    private fun show(account: NativeAccount) = compose.setContent {
        CompositionLocalProvider(LocalWorkspaceAccount provides account) {
            OkouTheme { NewConversationWelcome() }
        }
    }

    private fun assertOneGreeting(greetings: List<String>) =
        assertEquals(
            1,
            greetings.sumOf { compose.onAllNodesWithText(it).fetchSemanticsNodes().size },
        )
}
