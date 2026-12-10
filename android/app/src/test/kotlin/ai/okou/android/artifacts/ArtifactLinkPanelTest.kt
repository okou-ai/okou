package ai.okou.android.artifacts

import ai.okou.android.ChatListApiFixture
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.chat.ConversationTestClipboard
import ai.okou.android.jsonResponse
import ai.okou.android.state.rememberArtifactPageState
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32, 35], qualifiers = "en-rUS-w400dp-h800dp")
class ArtifactLinkPanelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun privateWebsiteCopyDismissesTheSharePanelOnlyOnSuccess() {
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000003"
            val workspaceId = api.identity.workspaceId
            val siteAddress = "https://fixture.okou.app/"
            val confirmedAddress = "https://launch.example.com/"
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/org" -> jsonResponse("""{"id":"$workspaceId","name":"Launch team"}""")
                    "/api/host/sites/fixture/url" ->
                        jsonResponse(
                            """{"siteId":"$id","publicSlug":"fixture","url":"$siteAddress","isActive":true,"effectiveUrl":"$confirmedAddress"}""",
                        )
                    "/api/artifacts/$id/visibility" ->
                        jsonResponse(
                            """{"artifactId":"$id","kind":"hosted-site","visibility":"private","ownerUrl":"$confirmedAddress","shareUrl":null,"shortUrl":null,"organization":{"id":"$workspaceId","name":"Launch team"}}""",
                        )
                    else -> previous(request)
                }
            }
            val model = compose.runOnIdle {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            val clipboard = ConversationTestClipboard()
            val source = ArtifactLinkSource.Website(siteAddress.toHttpUrl(), id, artifactId = id)
            compose.setContent {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    OkouTheme(dark = false) {
                        val state = model.state.collectAsStateWithLifecycle().value
                        val page = rememberArtifactPageState()
                        val save = rememberArtifactSaveLauncher(model, page)
                        val export =
                            rememberArtifactExportControls(model, state, page, id, save, null)
                        Box(Modifier.fillMaxSize()) {
                            ArtifactLinkControls(
                                id,
                                source,
                                "Launch site",
                                model,
                                export.onLinkCopyFeedback,
                            ) {
                                ArtifactOverflowMenu(R.string.artifact_more_actions, it)
                            }
                            ArtifactActionFeedback(
                                export.snackbar,
                                Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    }
                }
            }
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Share link").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText(confirmedAddress)).fetchSemanticsNodes().isNotEmpty()
            }
            val panel = compose.onNodeWithTag("artifact_share_link_panel")
            val copy = compose.onNodeWithText("Copy link")
            val buttonBounds = copy.getUnclippedBoundsInRoot()
            val error = compose.onNodeWithText("Couldn’t copy link.")

            compose.runOnIdle { clipboard.rejection = CancellationException("Copy cancelled") }
            copy.performClick()
            panel.assertIsDisplayed()
            error.assertDoesNotExist()

            compose.runOnIdle {
                clipboard.rejection = SecurityException("Clipboard write rejected")
            }
            copy.performClick()
            panel.assertIsDisplayed()
            error.assertIsDisplayed()
            compose.onNodeWithText(confirmedAddress).assertIsDisplayed()
            compose.onNodeWithTag("artifact_action_feedback").assertDoesNotExist()
            assertEquals(buttonBounds, copy.getUnclippedBoundsInRoot())
            assertNull(runBlocking { clipboard.getClipEntry() })

            compose.runOnIdle { clipboard.rejection = null }
            copy.performClick()
            panel.assertDoesNotExist()
            val copied = runBlocking { clipboard.getClipEntry()?.clipData?.getItemAt(0)?.text }
            assertEquals(confirmedAddress, copied?.toString())
            val confirmation =
                compose.onNodeWithText("Link copied. Only you and invited people can open it.")
            if (Build.VERSION.SDK_INT == 32) confirmation.assertIsDisplayed()
            else confirmation.assertDoesNotExist()
        }
    }

    @Test
    @Config(sdk = [35])
    fun linkCopyFailureRetiresQueuedCopyConfirmationBehindAnActiveError() {
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000004"
            val model = compose.runOnIdle {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            lateinit var export: ArtifactExportControls
            compose.setContent {
                OkouTheme(dark = false) {
                    val state = model.state.collectAsStateWithLifecycle().value
                    val page = rememberArtifactPageState()
                    val save = rememberArtifactSaveLauncher(model, page)
                    export = rememberArtifactExportControls(model, state, page, id, save, null)
                    ArtifactActionFeedback(export.snackbar)
                }
            }
            val browserError =
                compose.onNodeWithText(compose.activity.getString(R.string.browser_unavailable))
            val copyError =
                compose.onNodeWithText(
                    compose.activity.getString(R.string.artifact_link_copy_failed),
                )
            val copySuccess =
                compose.onNodeWithText(compose.activity.getString(R.string.artifact_link_copied))

            compose.runOnIdle {
                export.onBrowserLaunchFailure()
                export.onLinkCopyFeedback(CopyFeedbackNotice(R.string.artifact_link_copied))
            }
            browserError.assertIsDisplayed()
            copySuccess.assertDoesNotExist()

            compose.runOnIdle {
                export.onLinkCopyFeedback(
                    CopyFeedbackNotice(R.string.artifact_link_copy_failed, isError = true),
                )
                export.snackbar.currentSnackbarData?.dismiss()
            }
            copyError.assertIsDisplayed()
            browserError.assertDoesNotExist()

            compose.runOnIdle { export.snackbar.currentSnackbarData?.dismiss() }
            copyError.assertDoesNotExist()
            copySuccess.assertDoesNotExist()
        }
    }

    @Test
    @Config(sdk = [35])
    fun openingSharePanelCancelsAPendingOverflowCopy() {
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000005"
            val workspaceId = api.identity.workspaceId
            val siteAddress = "https://fixture.okou.app/"
            val confirmedAddress = "https://launch.example.com/"
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/org" -> jsonResponse("""{"id":"$workspaceId","name":"Launch team"}""")
                    "/api/host/sites/fixture/url" ->
                        jsonResponse(
                            """{"siteId":"$id","publicSlug":"fixture","url":"$siteAddress","isActive":true,"effectiveUrl":"$confirmedAddress"}""",
                        )
                    "/api/artifacts/$id/visibility" ->
                        jsonResponse(
                            """{"artifactId":"$id","kind":"hosted-site","visibility":"private","ownerUrl":"$confirmedAddress","shareUrl":null,"shortUrl":null,"organization":{"id":"$workspaceId","name":"Launch team"}}""",
                        )
                    else -> previous(request)
                }
            }
            val model = compose.runOnIdle {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val clipboard =
                object : Clipboard {
                    override suspend fun getClipEntry(): ClipEntry? = null

                    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                        started.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                }
            val source = ArtifactLinkSource.Website(siteAddress.toHttpUrl(), id, artifactId = id)
            compose.setContent {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    OkouTheme(dark = false) {
                        val state = model.state.collectAsStateWithLifecycle().value
                        val page = rememberArtifactPageState()
                        val save = rememberArtifactSaveLauncher(model, page)
                        val export =
                            rememberArtifactExportControls(model, state, page, id, save, null)
                        Box(Modifier.fillMaxSize()) {
                            ArtifactLinkControls(
                                id,
                                source,
                                "Launch site",
                                model,
                                export.onLinkCopyFeedback,
                            ) {
                                ArtifactOverflowMenu(R.string.artifact_more_actions, it)
                            }
                            ArtifactActionFeedback(
                                export.snackbar,
                                Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    }
                }
            }
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("Copy link")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Copy link").performClick()
            compose.waitUntil(5_000) { started.isCompleted }

            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Share link").performClick()
            compose.waitUntil(5_000) { cancelled.isCompleted }
            compose.onNodeWithTag("artifact_share_link_panel").assertIsDisplayed()
            compose.onNodeWithTag("artifact_action_feedback").assertDoesNotExist()
        }
    }
}
