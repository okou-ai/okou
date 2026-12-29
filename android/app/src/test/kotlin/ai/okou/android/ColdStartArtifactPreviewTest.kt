package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.DirectConnectorDetailScreen
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.*
import java.time.*
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ColdStartArtifactPreviewTest : ActivityComposeFixture() {

    private fun assertLoadingThenRecovery(loading: SemanticsNodeInteraction, fail: () -> Unit) {
        loading.assertDoesNotExist()
        advanceAndExpect(ContentReadFeedbackDelayMillis + 48) { loading.assertIsDisplayed() }
        compose.runOnIdle(fail)
        assertDisplayedWithout(text("Workspace recovery"), loading)
    }

    @Test
    fun restoredConnectorDetailShowsBackAndLoadingBeforeWorkspaceAccess() {
        var failed by mutableStateOf(false)
        var closed = false
        compose.setOkouContent {
            DirectConnectorDetailScreen(
                model = null,
                slug = "github",
                actionsEnabled = false,
                startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
                close = { closed = true },
            )
        }

        val back = desc("Back")
        back.assertDisplayedAndEnabled()
        assertLoadingThenRecovery(desc("Loading connectors…")) { failed = true }
        back.performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test
    fun revokedFavoriteLosesItsTitleWhileSearchTextIsStillComposing(): Unit =
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api)
            fixture.favoriteIds = setOf(fixture.checklist.id, fixture.summary.id)
            fixture.install()
            val model = artifactOwner(api)
            val ime = TestImeController()
            val query = ime.composeArtifactQuery(model, "Favorites", fixture.checklist.title, "bu")

            fixture.removedCatalogIds = setOf(fixture.checklist.id)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }

            waitSearchText("Unavailable")
            assertMissingThenDisplayed(text(fixture.checklist.title), text(fixture.summary.title))
            query.assertTextContains("bu").assertIsFocused()
        }

    private fun artifactOwner(
        api: ChatListApiFixture,
        key: String = "scoped",
    ): ArtifactCatalogModel = compose.runOnUiThread {
        ViewModelProvider(
            compose.activity,
            viewModelFactory {
                initializer { ArtifactCatalogModel(api.service.artifacts) { throw it } }
            },
        )[key, ArtifactCatalogModel::class.java]
    }

    private fun waitSearchNode(matcher: SemanticsMatcher) = waitExists(matcher, 5_000)

    private fun waitSearchText(value: String) = waitSearchNode(hasText(value))

    private fun TestImeController.composeArtifactQuery(
        model: ArtifactCatalogModel,
        filter: String,
        title: String,
        input: String,
    ): SemanticsNodeInteraction {
        setSearchContent(this) {
            WorkspaceHubStandalone(initialType = WorkspaceSearchType.Artifacts, artifacts = model)
        }
        clickThrough(tag("artifact_type_filter"), text(filter))
        waitSearchText(title)
        val query = tag("chat_search_query")
        query.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { connection != null }
        runConnection { setComposingText(input, 1) }
        query.assertTextContains(input).assertIsFocused()
        text(title).assertIsDisplayed()
        return query
    }

    private fun setSearchContent(ime: TestImeController? = null, content: @Composable () -> Unit) =
        compose.setOkouContent {
            if (ime != null) InterceptPlatformTextInput(ime.interceptor, content) else content()
        }
}
