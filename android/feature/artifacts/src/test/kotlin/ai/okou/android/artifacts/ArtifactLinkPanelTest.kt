package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactCatalogModel as CatalogModel
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.state.rememberArtifactPageState
import android.os.*
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class ArtifactLinkPanelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun model(api: ArtifactsTestApi) = compose.runOnUiThread {
        ViewModelProvider(
            compose.activity,
            viewModelFactory { initializer { CatalogModel(api.artifacts, sessionFailure = {}) } },
        )[CatalogModel::class.java]
    }

    @Test
    fun saveForInvitedPeopleCannotSubmitANewerPublicEditorDraft(): Unit =
        ArtifactsTestApi().use { api ->
            val id = "10000000-1000-4000-8000-000000000010"
            val source = ArtifactLinkSource.File(id)
            val model = model(api)
            val patches = AtomicInteger()
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") patches.incrementAndGet()
                val role = if (patches.get() == 0) "viewer" else "editor"
                filePolicy(id, "public", role, organizationId = api.workspaceId)
            }
            setLinkControls(id, source, "Release checklist", model)
            openOverflow("Manage access")
            compose.text("Manage access").performClick()
            compose.text("Invited people").performClick()
            val save = compose.text("Save").assertIsEnabled()
            save.performSemanticsAction(SemanticsActions.OnClick) { oldSave ->
                // Change the selection before Compose can replace the original Save callback.
                val editor = model.linkEditor(source)
                editor.select(ArtifactAudience.PUBLIC)
                editor.selectRole(ArtifactAudienceRole.EDITOR)
                assertTrue(oldSave())
                assertTrue(editor.state.value.canSave)
            }
            compose.text("Editor").assertIsSelected()
            assertEquals(0, patches.get())
            save.performClick()
            compose.awaitText("Current access · Anyone with the link · Link role · Editor")
            save.assertIsNotEnabled()
            assertEquals(1, patches.get())
        }

    @Test
    fun menuKeepsManageAccessAvailableWhenRecheckingAnUnconfirmedSiteSaveFails(): Unit =
        ArtifactsTestApi().use { api ->
            val id = "10000000-1000-4000-8000-000000000009"
            val address = "https://launch.example.com/"
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(id) }
            api.onVisibility(id) { sitePolicy(id, "private", null, address) }
            val model = model(api)
            val source = ArtifactLinkSource.SiteAlias("fixture", id, id)
            val catalog =
                ArtifactLinkSource.Website(
                    "https://fixture.okou.app/".toHttpUrl(),
                    id,
                    artifactId = id,
                )
            setLinkControls(id, source, "Launch site", model)
            val favorite = compose.runOnIdle { model.linkEditor(source) }
            val writer = compose.runOnIdle { model.linkEditor(catalog).also { it.refresh() } }
            awaitMainIdle {
                favorite.state.value.usable != null && writer.state.value.usable != null
            }

            val rechecks = AtomicInteger()
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") MockResponse().setResponseCode(500)
                else {
                    rechecks.incrementAndGet()
                    MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                }
            }
            compose.runOnIdle {
                writer.select(ArtifactAudience.PUBLIC)
                writer.save(writer.state.value)
            }
            awaitMainIdle { favorite.state.value.accessUnconfirmed }
            openOverflow()
            awaitMainIdle { rechecks.get() > 0 && favorite.state.value.canEdit }
            compose.awaitText("Couldn’t confirm access.")
            compose.text("Copy link").assertDoesNotExist()
            compose.text("Manage access").assertIsEnabled().performClick()
            compose.awaitText("Last confirmed access · Invited people")

            api.onVisibility(id) { sitePolicy(id, "public", null, address) }
            compose.text("Save").assertIsEnabled().performClick()
            compose.awaitText("Current access · Anyone with the link")
        }

    private fun openOverflow(awaitLabel: String? = null) {
        compose.desc("More actions").performClick()
        if (awaitLabel != null) compose.awaitText(awaitLabel)
    }

    private fun setLinkControls(
        id: String,
        source: ArtifactLinkSource,
        title: String,
        model: CatalogModel,
        clipboard: Clipboard? = null,
        interactive: (() -> Boolean)? = null,
        withFeedback: Boolean = false,
    ) = compose.setContent {
        CompositionLocalProvider(
            LocalClipboard provides (clipboard ?: LocalClipboard.current),
            LocalDestinationInteractive provides
                (interactive?.invoke() ?: LocalDestinationInteractive.current),
        ) {
            OkouTheme(dark = false) {
                val export =
                    if (withFeedback) {
                        val page = rememberArtifactPageState()
                        val artifactSaveLauncher = rememberArtifactSaveLauncher(model, page)
                        rememberArtifactExportControls(model, page, id, artifactSaveLauncher, null)
                    } else null
                Box(Modifier.fillMaxSize()) {
                    ArtifactLinkControls(
                        id,
                        source,
                        title,
                        model,
                        export?.onLinkCopyFeedback ?: {},
                    ) {
                        ArtifactOverflowMenu(UiR.string.chat_more_actions, it)
                    }
                    if (export != null)
                        ArtifactActionFeedback(
                            export.snackbar,
                            Modifier.align(Alignment.BottomCenter),
                        )
                }
            }
        }
    }

    private fun awaitMainIdle(condition: () -> Boolean) =
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
}
