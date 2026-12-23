package ai.okou.android

import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.assertSearchCount
import ai.okou.android.connectors.withConnectorHub
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h840dp", application = TestOkouApplication::class)
internal class WorkspaceSearchCompositionTest : ActivityComposeFixture() {
    private val ime = TestImeController()

    private fun startComposing(keyword: String, domain: String, count: Int) {
        val field = tag("chat_search_query")
        field.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText(keyword, 1)) }
        assertSearchCount(domain, count)
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        field.assertTextContains(keyword + "bu").assertIsFocused()
        assertSearchCount(domain, count)
    }

    @Test
    fun removedWorkflowDropsOutOfAllWhileComposing() = checkWorkflowRemoval(WorkspaceSearchType.All)

    @Test
    fun workflowCountTracksTheDirectoryWhileComposing() =
        checkWorkflowRemoval(WorkspaceSearchType.Workflows)

    private fun checkWorkflowRemoval(type: WorkspaceSearchType) {
        WorkflowApiFixture().use { fixture ->
            val model = compose.runOnUiThread {
                compose.activity.viewModelStore
                    .testModel {
                        WorkflowModel(fixture.service.workflowService, { true }, { throw it })
                    }
                    .apply {
                        if (type == WorkspaceSearchType.All) searchVisibilityChanged(true)
                        else visibilityChanged(true)
                        foregroundChanged(true)
                    }
            }
            compose.setOkouContent {
                InterceptPlatformTextInput(ime.interceptor) {
                    WorkspaceHubStandalone(initialType = type, workflows = model)
                }
            }

            startComposing("release", "Workflows", 2)
            val original = fixture.releaseTitle
            fixture.releaseTitle = "Updated release plan"
            compose.runOnIdle { model.realtimeChanged(resync = true) }
            waitIdle {
                val state = model.state.value
                !state.catalogRefreshing &&
                    state.catalog?.any { it.displayName == fixture.releaseTitle } == true
            }
            text(original).assertIsDisplayed()
            assertSearchCount("Workflows", 2)

            fixture.releaseInCatalog = false
            compose.runOnIdle { model.realtimeChanged(resync = true) }

            assertSearchCount("Workflows", 1)
            text(original).assertDoesNotExist()
            text(fixture.sharedTitle).assertIsDisplayed()
            tag("chat_search_query").assertTextContains("releasebu").assertIsFocused()
        }
    }

    @Test
    fun deniedCustomCatalogDropsItsHitAndTotalWhileComposing() {
        val custom =
            FixtureCustomConnector(
                "52000000-0000-4000-8000-000000000001",
                "_reports",
                "Google Reports",
            )
        compose.withConnectorHub(
            initialType = WorkspaceSearchType.All,
            configure = { it.addCustomConnector(custom) },
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { fixture, model ->
            startComposing("Google", "Connectors", 3)
            text(custom.displayName).assertIsDisplayed()
            fixture.rejectCustomConnectorsStatus = 403
            compose.runOnIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            waitGone(hasText(custom.displayName))
            assertSearchCount("Connectors", null)
            text("Google Drive").assertIsDisplayed()
            tag("chat_search_query").assertTextContains("Googlebu").assertIsFocused()
        }
    }
}
