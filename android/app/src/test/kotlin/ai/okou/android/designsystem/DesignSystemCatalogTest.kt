package ai.okou.android.designsystem

import ai.okou.android.ActivityLaunchFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.designsystem.catalog.CatalogPage
import ai.okou.android.designsystem.catalog.DesignSystemCatalogActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Test
import org.robolectric.annotation.Config

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = TestOkouApplication::class,
)
internal class DesignSystemCatalogTest :
    ActivityLaunchFixture<DesignSystemCatalogActivity>({
        createAndroidComposeRule<DesignSystemCatalogActivity>(it)
    }) {

    @Test
    fun opensAPageAndReturnsToTheIndex() {
        val page = CatalogPage.Color
        compose.onNodeWithText(page.title).performClick()
        compose.onNodeWithText(page.summary).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText(page.title).assertHasClickAction().assertIsDisplayed()
    }
}
