package ai.okou.android.state

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaSavedStateTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun browserFocusMediaPlaybackExpandedAndWebScrollSurviveStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var browserFocusReturn: MutableState<Boolean>
        lateinit var mediaOpened: MutableState<Boolean>
        lateinit var mediaPosition: MutableLongState
        lateinit var expandedDefault: MutableState<Boolean>
        lateinit var expandedInitially: MutableState<Boolean>
        lateinit var webScroll: MutableIntState
        restoration.setContent {
            browserFocusReturn = rememberArtifactBrowserFocusReturn()
            mediaOpened = rememberArtifactMediaOpened()
            mediaPosition = rememberArtifactMediaPosition()
            expandedDefault = rememberImageViewerExpanded()
            expandedInitially = rememberImageViewerExpanded(initiallyExpanded = true)
            webScroll = rememberArtifactWebScroll()
        }

        compose.runOnIdle {
            assertFalse(browserFocusReturn.value)
            assertFalse(mediaOpened.value)
            assertEquals(0L, mediaPosition.longValue)
            assertFalse(expandedDefault.value)
            assertTrue(expandedInitially.value)
            assertEquals(0, webScroll.intValue)
            browserFocusReturn.value = true
            mediaOpened.value = true
            mediaPosition.longValue = 42_500L
            expandedDefault.value = true
            expandedInitially.value = false
            webScroll.intValue = 360
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertTrue(browserFocusReturn.value)
            assertTrue(mediaOpened.value)
            assertEquals(42_500L, mediaPosition.longValue)
            assertTrue(expandedDefault.value)
            assertFalse(expandedInitially.value)
            assertEquals(360, webScroll.intValue)
        }
    }

    @Test
    fun imageViewerStateSavesCurrentAndPendingViewpointsAcrossRestoration() {
        val restoration = StateRestorationTester(compose)
        var liveViewpoint: ArtifactImageViewpoint? = ArtifactImageViewpoint(2.5f, 120f, 80f)
        lateinit var viewer: ArtifactImageViewerState
        restoration.setContent { viewer = rememberArtifactImageViewerState { liveViewpoint } }

        compose.runOnIdle { assertNull(viewer.pendingViewpoint) }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(ArtifactImageViewpoint(2.5f, 120f, 80f), viewer.pendingViewpoint)
            liveViewpoint = ArtifactImageViewpoint(1f, 0f, 0f)
        }

        // Unconsumed pendingViewpoint takes precedence over liveViewpoint on subsequent saves.
        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(ArtifactImageViewpoint(2.5f, 120f, 80f), viewer.pendingViewpoint)
            viewer.pendingViewpoint = null
            liveViewpoint = null
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertNull(viewer.pendingViewpoint) }
    }

    @Test
    fun imageViewerStateRestoresLegacyFourElementFormatWithLeadingExpandedFlag() {
        val initialRegistry = SaveableStateRegistry(restoredValues = null) { true }
        val registryState = mutableStateOf(initialRegistry)
        val mounted = mutableStateOf(true)
        lateinit var viewer: ArtifactImageViewerState
        compose.setContent {
            if (mounted.value) {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registryState.value) {
                    viewer = rememberArtifactImageViewerState { null }
                }
            }
        }

        lateinit var savedKeys: Set<String>
        compose.runOnIdle {
            savedKeys = initialRegistry.performSave().keys
            assertEquals(1, savedKeys.size)
            mounted.value = false
        }

        compose.runOnIdle {
            val legacyValues = mapOf(savedKeys.single() to listOf(listOf(true, 3.0f, 64f, 96f)))
            registryState.value = SaveableStateRegistry(restoredValues = legacyValues) { true }
            mounted.value = true
        }

        compose.runOnIdle {
            assertEquals(ArtifactImageViewpoint(3.0f, 64f, 96f), viewer.pendingViewpoint)
        }
    }
}
