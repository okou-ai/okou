package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.state.rememberArtifactPageState
import android.os.Build
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32, 35], qualifiers = "en-rUS-w400dp-h800dp")
class ArtifactLinkPanelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun model(api: ArtifactsTestApi) = compose.runOnUiThread {
        ViewModelProvider(
            compose.activity,
            viewModelFactory {
                initializer {
                    ArtifactCatalogModel(api.artifacts, sessionFailure = {})
                }
            },
        )[ArtifactCatalogModel::class.java]
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeTextRevealsTheWorkspaceChoiceWithoutMovingSaveOffScreen() {
        val scale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            ArtifactsTestApi().use { api ->
                val id = "10000000-1000-4000-8000-000000000006"
                val address = "https://app.okou.ai/artifacts/launch.md"
                api.onVisibility(id) {
                    filePolicy(id, "organization", "viewer", address, address, api.workspaceId)
                }
                setLinkControls(id, ArtifactLinkSource.File(id), "Release checklist", model(api))
                compose.onNodeWithContentDescription("More actions").performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodes(hasText("Manage access")).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Manage access").performClick()
                compose
                    .onNodeWithText("Workspace members and invited people")
                    .assertIsSelected()
                    .assertIsDisplayed()
                val save = compose.onNodeWithText("Save")
                save.assertIsDisplayed().assertIsNotEnabled()
                compose
                    .onNodeWithText("Editor")
                    .performScrollTo()
                    .assertIsDisplayed()
                    .performClick()
                save.assertIsDisplayed().assertIsEnabled()
            }
        } finally {
            RuntimeEnvironment.setFontScale(scale)
        }
    }

    @Test
    fun privateWebsiteCopyDismissesTheSharePanelOnlyOnSuccess() {
        ArtifactsTestApi().use { api ->
            val id = "10000000-1000-4000-8000-000000000003"
            val siteAddress = "https://fixture.okou.app/"
            val confirmedAddress = "https://launch.example.com/"
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(id) }
            api.onVisibility(id) {
                sitePolicy(id, "private", role = null, confirmedAddress, api.workspaceId)
            }
            val clipboard = ArtifactsTestClipboard()
            val source = ArtifactLinkSource.Website(siteAddress.toHttpUrl(), id, artifactId = id)
            setLinkControls(
                id,
                source,
                "Launch site",
                model(api),
                clipboard = clipboard,
                withFeedback = true,
            )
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
        ArtifactsTestApi().use { api ->
            val id = "10000000-1000-4000-8000-000000000004"
            val model = model(api)
            lateinit var export: ArtifactExportControls
            compose.setContent {
                OkouTheme(dark = false) {
                    val page = rememberArtifactPageState()
                    val save = rememberArtifactSaveLauncher(model, page)
                    export = rememberArtifactExportControls(model, page, id, save, null)
                    ArtifactActionFeedback(export.snackbar)
                }
            }
            val browserError =
                compose.onNodeWithText(compose.activity.getString(UiR.string.browser_unavailable))
            val copyError =
                compose.onNodeWithText(
                    compose.activity.getString(ArtifactsR.string.artifact_link_copy_failed),
                )
            val copySuccess =
                compose.onNodeWithText(
                    compose.activity.getString(ArtifactsR.string.artifact_link_copied),
                )

            compose.runOnIdle {
                export.onBrowserLaunchFailure()
                export.onLinkCopyFeedback(
                    CopyFeedbackNotice(ArtifactsR.string.artifact_link_copied),
                )
            }
            browserError.assertIsDisplayed()
            copySuccess.assertDoesNotExist()

            compose.runOnIdle {
                export.onLinkCopyFeedback(
                    CopyFeedbackNotice(ArtifactsR.string.artifact_link_copy_failed, isError = true),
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
        ArtifactsTestApi().use { api ->
            val id = "10000000-1000-4000-8000-000000000005"
            val siteAddress = "https://fixture.okou.app/"
            val confirmedAddress = "https://launch.example.com/"
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(id) }
            api.onVisibility(id) {
                sitePolicy(id, "private", role = null, confirmedAddress, api.workspaceId)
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
            setLinkControls(
                id,
                source,
                "Launch site",
                model(api),
                clipboard = clipboard,
                withFeedback = true,
            )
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

    @Test
    @Config(sdk = [35])
    fun nonInteractiveUnderlayDoesNotPrefetchLinkAccess() {
        ArtifactsTestApi().use { api ->
            val id = "10000000-1000-4000-8000-000000000007"
            val address = "https://app.okou.ai/artifacts/launch.md"
            val reads = AtomicInteger()
            api.onVisibility(id) {
                reads.incrementAndGet()
                filePolicy(id, "private", ownerUrl = address, organizationId = api.workspaceId)
            }
            val model = model(api)
            var interactive by mutableStateOf(false)
            setLinkControls(
                id,
                ArtifactLinkSource.File(id),
                "Release checklist",
                model,
                interactive = { interactive },
            )
            compose.waitForIdle()
            assertEquals(0, reads.get())

            compose.runOnIdle { interactive = true }
            compose.waitForIdle()
            awaitMainIdle {
                reads.get() == 1 &&
                    model.linkEditor(ArtifactLinkSource.File(id)).state.value.usable != null
            }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Copy link").assertIsDisplayed()
            compose.onNodeWithText("Checking access…").assertDoesNotExist()
            assertEquals(1, reads.get())
        }
    }

    @Test
    @Config(sdk = [35])
    fun menuOpenAfterLifecyclePauseRevalidatesInBackgroundWithoutLoading() {
        ArtifactsTestApi().use { api ->
            val id = "10000000-1000-4000-8000-000000000008"
            val ownerAddress = "https://app.okou.ai/artifacts/launch.md"
            val sharedAddress = "https://app.okou.ai/artifacts/shared.md"
            val reads = AtomicInteger()
            api.onVisibility(id) {
                if (reads.incrementAndGet() == 1) {
                    filePolicy(
                        id,
                        "private",
                        ownerUrl = ownerAddress,
                        organizationId = api.workspaceId,
                    )
                } else {
                    filePolicy(
                        id,
                        "public",
                        ownerUrl = ownerAddress,
                        shareAddress = sharedAddress,
                        organizationId = api.workspaceId,
                    )
                }
            }
            val model = model(api)
            setLinkControls(id, ArtifactLinkSource.File(id), "Release checklist", model)
            awaitMainIdle {
                reads.get() == 1 &&
                    model.linkEditor(ArtifactLinkSource.File(id)).state.value.usable != null
            }

            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()

            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Copy link").assertIsDisplayed()
            compose.onNodeWithText("Checking access…").assertDoesNotExist()
            awaitMainIdle {
                reads.get() == 2 &&
                    compose.onAllNodes(hasText("Share link")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Share link").assertIsDisplayed()
        }
    }

    private fun setLinkControls(
        id: String,
        source: ArtifactLinkSource,
        title: String,
        model: ArtifactCatalogModel,
        clipboard: Clipboard? = null,
        interactive: (() -> Boolean)? = null,
        withFeedback: Boolean = false,
    ) {
        compose.setContent {
            val provided = buildList {
                if (clipboard != null) add(LocalClipboard provides clipboard)
                if (interactive != null) add(LocalDestinationInteractive provides interactive())
            }
            CompositionLocalProvider(*provided.toTypedArray()) {
                OkouTheme(dark = false) {
                    if (withFeedback) {
                        val page = rememberArtifactPageState()
                        val save = rememberArtifactSaveLauncher(model, page)
                        val export = rememberArtifactExportControls(model, page, id, save, null)
                        Box(Modifier.fillMaxSize()) {
                            ArtifactLinkControls(
                                id,
                                source,
                                title,
                                model,
                                export.onLinkCopyFeedback,
                            ) {
                                ArtifactOverflowMenu(UiR.string.chat_more_actions, it)
                            }
                            ArtifactActionFeedback(
                                export.snackbar,
                                Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    } else {
                        ArtifactLinkControls(id, source, title, model, {}) {
                            ArtifactOverflowMenu(UiR.string.chat_more_actions, it)
                        }
                    }
                }
            }
        }
    }

    private fun awaitMainIdle(condition: () -> Boolean) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }
}
