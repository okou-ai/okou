package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.*
import ai.okou.android.feature.connectors.R as ConnectorsR
import androidx.compose.runtime.*
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.*
import java.time.*
import java.util.concurrent.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ColdStartArtifactPreviewTest : ActivityComposeFixture() {

    @Test
    fun restoredConnectorDetailShowsBackAndLoadingBeforeWorkspaceAccess() {
        var closed = false
        compose.setOkouContent {
            DirectConnectorDetailScreen(
                model = null,
                slug = "github",
                actionsEnabled = false,
                close = { closed = true },
            )
        }

        val back = desc("Back")
        back.assertDisplayedAndEnabled()
        val loading = desc("Loading connectors…")
        loading.assertDoesNotExist()
        advanceAndExpect(ContentReadFeedbackDelayMillis + 48) { loading.assertIsDisplayed() }
        back.performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test
    fun failedStartupConnectorDetailShowsReadErrorInsteadOfSkeleton() {
        compose.setOkouContent {
            DirectConnectorDetailScreen(
                model = null,
                slug = "github",
                actionsEnabled = false,
                state =
                    ConnectorUiState(
                        target = ConnectorTarget.Builtin("github"),
                        detail = ConnectorRead(failure = ConnectorReadFailure.Sustained),
                    ),
                close = {},
            )
        }
        advanceAndExpect(ContentReadFeedbackDelayMillis + 48) {
            text(compose.activity.getString(ConnectorsR.string.connector_load_failed_title))
                .assertIsDisplayed()
        }
        desc("Loading connectors…").assertDoesNotExist()
    }

    @Test
    fun revokedFavoriteLosesItsTitleWhileSearchTextIsStillComposing(): Unit =
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api)
            fixture.favoriteIds = setOf(fixture.checklist.id, fixture.summary.id)
            fixture.install()
            // The standalone model has no workspace observer. Load the directory to
            // establish that this server still authorizes favorites on each read.
            runBlocking {
                api.service.artifacts.refreshDirectory(
                    api.identity.userId,
                    api.identity.workspaceId,
                )
            }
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
