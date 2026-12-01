package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactsRoute
import android.os.Looper
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ColdStartArtifactPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun restoredSearchPreviewCanCloseWhileWaitingForTheWorkspace() {
        var closed = false
        compose.setContent {
            OkouTheme(false) {
                ArtifactsRoute(
                    model = null,
                    threads = emptyList(),
                    listWidth = null,
                    onClose = { closed = true },
                    onSource = {},
                    searchArtifactId = "restored-artifact",
                )
            }
        }
        val close = compose.onNodeWithContentDescription("Close artifact preview")
        close.assertIsDisplayed().assertIsEnabled()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()
        compose.onNodeWithTag("artifact_catalog").assertDoesNotExist()
        close.performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test
    fun restoredPresentationKeepsTheSkeletonUntilTheDocumentIsVisible() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val owner = compose.runOnIdle {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer { ArtifactCatalogModel(api.service.artifacts) { throw it } }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            val grantResponse = CountDownLatch(1)
            fixture.beforeSitePreview = { check(grantResponse.await(10, TimeUnit.SECONDS)) }
            var model by mutableStateOf<ArtifactCatalogModel?>(null)
            try {
                compose.setContent {
                    OkouTheme(false) {
                        ArtifactsRoute(
                            model,
                            threads = emptyList(),
                            listWidth = null,
                            onClose = {},
                            onSource = {},
                            searchArtifactId = fixture.slides.id,
                        )
                    }
                }
                val loading = compose.onNodeWithTag("artifact_preview_loading")
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                loading.assertIsDisplayed()

                compose.mainClock.autoAdvance = false
                compose.runOnIdle {
                    model = owner
                    Snapshot.sendApplyNotifications()
                }
                val mountedPreview = compose.onAllNodesWithTag("artifact_preview")
                // Mount the scoped body before a replacement loading deadline could elapse.
                compose.mainClock.advanceTimeUntil(128) {
                    shadowOf(Looper.getMainLooper()).idle()
                    mountedPreview.fetchSemanticsNodes().isNotEmpty()
                }
                loading.assertIsDisplayed()

                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    fixture.requestedSiteGrants.isNotEmpty()
                }
                grantResponse.countDown()
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    owner.state.value.preview?.content is ArtifactContent.HostedPresentation
                }
                compose.mainClock.advanceTimeBy(32)
                loading.assertIsDisplayed()

                compose.runOnIdle {
                    val view =
                        compose.activity.window.decorView.allViews
                            .filterIsInstance<WebView>()
                            .single()
                    view.webViewClient.onPageCommitVisible(
                        view,
                        checkNotNull(shadowOf(view).lastLoadedUrl),
                    )
                }
                compose.mainClock.autoAdvance = true
                loading.assertDoesNotExist()
            } finally {
                grantResponse.countDown()
                compose.mainClock.autoAdvance = true
            }
        }
    }
}
