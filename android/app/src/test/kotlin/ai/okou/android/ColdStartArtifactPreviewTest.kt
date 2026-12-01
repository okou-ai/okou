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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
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
    @OptIn(ExperimentalTestApi::class)
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun restoredWidePreviewKeepsBackFocusWhenTheModelAttaches() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.setInTouchMode(false)
            try {
                compose.activityRule.scenario.recreate()
                val (warm, scoped) =
                    compose.runOnIdle {
                        val models =
                            ViewModelProvider(
                                compose.activity,
                                viewModelFactory {
                                    initializer {
                                        ArtifactCatalogModel(api.service.artifacts) { throw it }
                                    }
                                },
                            )
                        models["warm", ArtifactCatalogModel::class.java] to
                            models["scoped", ArtifactCatalogModel::class.java]
                    }
                var model by mutableStateOf<ArtifactCatalogModel?>(warm)
                val restoration = StateRestorationTester(compose)
                restoration.setContent {
                    OkouTheme(false) {
                        ArtifactsRoute(model, emptyList(), 360, onClose = {}, onSource = {})
                    }
                }
                val artifact = hasTestTag("artifact_row") and hasText(fixture.summary.title)
                compose.waitUntilExactlyOneExists(artifact, 10_000)
                compose.onNode(artifact).performClick()
                val back = compose.onNodeWithContentDescription("Back to artifacts")
                back.assertIsDisplayed()
                compose.runOnIdle { model = null }
                restoration.emulateSavedInstanceStateRestore()

                back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                back.assertIsFocused()
                compose.runOnIdle { model = scoped }
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_preview_title"), 10_000)
                back.assertIsFocused()
            } finally {
                instrumentation.resetInTouchMode()
            }
        }
    }

    @Test
    fun restoredPresentationKeepsBackFocusAndLoadingThroughTheScopedRead() {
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
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.setInTouchMode(false)
            try {
                compose.activityRule.scenario.recreate()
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
                val back = compose.onNodeWithContentDescription("Close artifact preview")
                back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                back.assertIsFocused()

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
                back.assertIsFocused()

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
                instrumentation.resetInTouchMode()
            }
        }
    }
}
