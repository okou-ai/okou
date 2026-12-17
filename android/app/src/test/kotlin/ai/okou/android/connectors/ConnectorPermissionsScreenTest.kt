package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class ConnectorPermissionsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun categoryBatchDoesNotChangeOtherEndpointsAndSearchMatchesDescription() =
        withEditor { fixture, model ->
            awaitText("Calendar")
            compose.onNodeWithText("读取日历与日程").assertDoesNotExist()
            compose.onNodeWithContentDescription("Change policies for Calendar").performClick()
            compose.onNodeWithText("Allow for 1h").performClick()
            compose.onNodeWithText("Apply").assertIsEnabled()
            compose.onNodeWithText("Other endpoints").assertIsDisplayed()
            compose.runOnIdle {
                assertTrue(OTHER_CONNECTOR_ENDPOINTS !in model.uiState.value.permissionDraft.edits)
            }
            compose
                .onNodeWithContentDescription("Search permissions")
                .performTextReplacement("Read saved")
            awaitText("读取日历与日程")
            compose.onNodeWithText("Calendar").assertDoesNotExist()
            compose.onNodeWithText("创建和更新日程").assertDoesNotExist()
            compose.onNodeWithText("Cancel").performClick()
            awaitText("Discard unsaved changes?")
            assertTrue(fixture.firewallWrites.isEmpty())
            compose.onNodeWithText("Discard").performClick()
            compose.onNodeWithText("Apply").assertDoesNotExist()
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h450dp-night")
    fun shortDarkWindowAtLargeTypeKeepsSearchAndOverflowReachable() {
        val originalScale = RuntimeEnvironment.getApplication().resources.configuration.fontScale
        RuntimeEnvironment.setFontScale(2f)
        try {
            compose.activityRule.scenario.recreate()
            withEditor(dark = true) { _, _ ->
                awaitText("Calendar")
                compose.onNodeWithContentDescription("Search permissions").assertIsDisplayed()
                compose
                    .onNodeWithTag("connector-permissions-list")
                    .performScrollToNode(hasText("Apply"))
                compose.onNodeWithText("Apply").assertIsDisplayed().assertIsNotEnabled()
                compose.onNodeWithContentDescription("More actions").performClick()
                compose.onNodeWithText("Reset to defaults").assertIsDisplayed().assertIsNotEnabled()
            }
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test fun refreshFailureOverlaysTheListBottomAbovePinnedActions() = assertBottomReadFeedback()

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h450dp-night")
    fun refreshFailureOverlaysTheListBottomWithInlineActions() =
        assertBottomReadFeedback(dark = true)

    @Test
    fun expandedGroupsSeparateTheNextHeadingAndKeepRowsSegmented() =
        withEditor(
            configure = {
                it.firewallCatalogNamesForSlug = {
                    listOf("calendars:read", "calendars:write", "events:read")
                }
                it.firewallPermissionCategories =
                    Json.parseToJsonElement(
                            """
                            {
                              "categories": {
                                "calendars:read": "Calendar",
                                "calendars:write": "Calendar",
                                "events:read": "Events"
                              },
                              "displayOrder": ["Calendar", "Events"]
                            }
                            """
                                .trimIndent(),
                        )
                        .jsonObject
            },
        ) { _, _ ->
            awaitText("Calendar")
            compose.onNodeWithText("Calendar").performClick()
            compose.onNodeWithText("Events").performClick()

            fun rowBounds(text: String) =
                compose
                    .onNode(hasText(text) and hasClickAction())
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()

            val first = rowBounds("calendars:read")
            val last = rowBounds("calendars:write")
            val heading = rowBounds("Events")
            assertTrue(last.top - first.bottom in 1.5.dp..2.5.dp)
            assertTrue(heading.top - last.bottom in 11.dp..13.dp)
            rowBounds("events:read")
        }

    @Test
    fun recreatingTheViewPreservesTheUnappliedDraft() {
        val restoration = StateRestorationTester(compose)
        withEditor(restoration = restoration) { fixture, _ ->
            awaitText("Calendar")
            compose.onNodeWithContentDescription("Change policies for Calendar").performClick()
            compose.onNodeWithText("Allow for 1h").performClick()
            restoration.emulateSavedInstanceStateRestore()
            awaitText("Apply")
            compose.onNodeWithText("Apply").assertIsEnabled()
            assertTrue(fixture.firewallWrites.isEmpty())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h900dp")
    fun directoryPermissionsPushesInsideTheWideDetailPane() =
        withEditor(wide = true) { _, _ ->
            val entry = "connector-$CONNECTOR_CALENDAR"
            compose.waitUntilAtLeastOneExists(hasTestTag(entry), 10_000)
            compose.onNodeWithTag(entry).performClick()
            awaitText("Permissions")
            compose.onNodeWithText("Permissions").performClick()
            awaitText("Apply")
            compose.onNodeWithTag("connector-directory").assertIsDisplayed()
            compose
                .onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasTestTag("connector-permissions-screen")),
                )
                .performClick()
            compose.onNodeWithText("Accounts").assertIsDisplayed()
            compose.onNodeWithTag(entry).assertIsDisplayed()
        }

    @Test
    fun unconnectedServiceShowsReadOnlyDefaultsWithoutEditControls() =
        withEditor(slug = "gmail", categorized = false) { fixture, _ ->
            awaitText("Connect an account to edit these permissions.")
            compose.onNodeWithText("读取邮件").assertIsDisplayed()
            compose.onNodeWithText("Other endpoints").assertIsDisplayed()
            assertTrue(
                compose.onAllNodesWithText("Ask each time").fetchSemanticsNodes().isNotEmpty(),
            )
            compose.onNodeWithText("Apply").assertDoesNotExist()
            compose.onNodeWithText("Cancel").assertDoesNotExist()
            compose.onNodeWithContentDescription("More actions").assertDoesNotExist()
            assertTrue(fixture.firewallReads.isEmpty())
        }

    @Test
    fun transientAccountReadFailureShowsLoadFailureWithoutRetryButton() =
        withEditor(
            categorized = false,
            configure = {
                it.failAccountReads = true
                it.accountRetryAfterSeconds = 0
                it.failChatOverview = true
            },
        ) { _, _ ->
            awaitText("Couldn’t load")
            compose
                .onNodeWithText("Connect an account to edit these permissions.")
                .assertDoesNotExist()
            compose.onNodeWithText("Retry").assertDoesNotExist()
            compose.onNodeWithText("Apply").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
        }

    @Test
    fun deniedAccountReadsShowPermissionFailureInsteadOfConnectPrompt() =
        withEditor(categorized = false, configure = { it.denyAccountReads = true }) { _, _ ->
            awaitText("Couldn’t load permissions.")
            compose
                .onNodeWithText("Couldn’t load permissions.")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose
                .onNodeWithText("Connect an account to edit these permissions.")
                .assertDoesNotExist()
            compose.onNodeWithText("读取日历与日程").assertIsDisplayed()
            compose.onNodeWithText("Apply").assertDoesNotExist()
            compose.onNodeWithContentDescription("More actions").assertDoesNotExist()
        }

    @Test
    fun uncategorizedAllPermissionsExcludesOtherEndpointsAndEmptySearchCanClear() =
        withEditor(categorized = false) { _, model ->
            awaitText("All permissions")
            compose.onNodeWithText("All permissions").performClick()
            compose.onNodeWithText("Allow for 1h").performClick()
            compose.onNodeWithText("Apply").assertIsEnabled()
            compose.runOnIdle {
                assertTrue(OTHER_CONNECTOR_ENDPOINTS !in model.uiState.value.permissionDraft.edits)
            }
            compose
                .onNodeWithContentDescription("Search permissions")
                .performTextReplacement("no-matching-rule")
            awaitText("Clear search")
            compose.onNodeWithText("Clear search").performClick()
            awaitText("All permissions")
        }

    @Test
    fun overviewDenialWithTransientAccountFailureShowsLoadFailureInsteadOfPermissionDenial() =
        withEditor(
            categorized = false,
            configure = {
                it.rejectOverviewStatus = 403
                it.failAccountReads = true
                it.accountRetryAfterSeconds = 0
            },
        ) { _, _ ->
            awaitText("Couldn’t load")
            compose.onNodeWithText("Couldn’t load permissions.").assertDoesNotExist()
            compose
                .onNodeWithText("Connect an account to edit these permissions.")
                .assertDoesNotExist()
            compose.onNodeWithText("Apply").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").assertIsEnabled()
        }

    @Test
    fun timedGrantDisplaysRemainingDurationAndApplyingAndResettingUpdatesScreen() =
        withEditor(
            categorized = true,
            configure = {
                it.setFirewallGrant(
                    CONNECTOR_CALENDAR,
                    "读取日历与日程",
                    "allow",
                    Clock.System.now() + 2.hours,
                )
            },
        ) { fixture, model ->
            awaitText("Calendar")
            compose.onNodeWithText("读取日历与日程").assertDoesNotExist()
            compose.onNodeWithText("Calendar").performClick()
            awaitText("读取日历与日程")
            compose.onNode(hasText("Allowed · ", substring = true)).assertIsDisplayed()

            compose.onNodeWithText("Other").performClick()
            awaitText("创建和更新日程")
            compose.onNodeWithText("创建和更新日程").performClick()
            compose.onNode(hasText("Deny") and hasAnyAncestor(isPopup())).performClick()
            compose.onNodeWithText("Apply").assertIsEnabled().performClick()
            awaitPermissionSave(fixture, model, 1, "patch")
            compose.onNodeWithText("Apply").assertIsNotEnabled()

            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Reset to defaults").assertIsEnabled().performClick()
            compose.onNodeWithText("Apply").assertIsEnabled().performClick()
            awaitPermissionSave(fixture, model, 2, "replace")
            compose.onNodeWithText("Apply").assertIsNotEnabled()
            assertTrue(
                compose
                    .onAllNodes(hasText("Allowed · ", substring = true))
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
        }

    @Test fun saveFailureAnimatesStatusHeightAndKeepsActionsAnchored() = assertSaveFailureLayout(1f)

    @Test fun saveFailureUpdatesStatusHeightImmediatelyAtZeroMotion() = assertSaveFailureLayout(0f)

    private fun assertSaveFailureLayout(animationScale: Float) =
        withEditor(
            categorized = false,
            animationScale = animationScale,
            configure = { it.firewallWriteStatus = 500 },
        ) { _, model ->
            awaitText("读取日历与日程")
            compose.onNodeWithText("读取日历与日程").performClick()
            compose.onNodeWithText("Allow for 1h").performClick()

            val list = compose.onNodeWithTag("connector-permissions-list")
            val apply = compose.onNodeWithText("Apply").assertIsEnabled()
            val cancel = compose.onNodeWithText("Cancel")
            val initialList = list.getUnclippedBoundsInRoot()
            val initialApply = apply.getUnclippedBoundsInRoot()
            val initialCancel = cancel.getUnclippedBoundsInRoot()

            compose.mainClock.autoAdvance = false
            val listDuringTransition =
                try {
                    apply.performClick()
                    compose.waitUntil(10_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        model.uiState.value.permissionSave == ConnectorPermissionSave.Failed
                    }
                    repeat(5) {
                        compose.mainClock.advanceTimeByFrame()
                        compose.waitForIdle()
                    }
                    assertEquals(initialApply, apply.getUnclippedBoundsInRoot())
                    assertEquals(initialCancel, cancel.getUnclippedBoundsInRoot())
                    list.getUnclippedBoundsInRoot()
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            val settledList = list.getUnclippedBoundsInRoot()
            assertEquals(initialList.top, settledList.top)
            assertTrue(settledList.bottom < initialList.bottom)
            if (animationScale == 0f) {
                assertEquals(settledList, listDuringTransition)
            } else {
                assertTrue(listDuringTransition.bottom < initialList.bottom)
                assertTrue(listDuringTransition.bottom > settledList.bottom)
            }
            compose
                .onNodeWithText("Couldn’t confirm permissions. Your changes are kept.")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            assertEquals(initialApply, apply.assertIsEnabled().getUnclippedBoundsInRoot())
            assertEquals(initialCancel, cancel.getUnclippedBoundsInRoot())
        }

    private fun assertBottomReadFeedback(dark: Boolean = false) =
        withEditor(dark = dark) { fixture, model ->
            awaitText("Calendar")
            compose.waitUntil(10_000) {
                val state = model.uiState.value
                state.permissions.startedAt == null && state.permissionGrants.startedAt == null
            }
            val list = compose.onNodeWithTag("connector-permissions-list")
            val viewport = list.getUnclippedBoundsInRoot()

            fixture.failPermissionReads = true
            compose.runOnIdle { model.resume() }

            val message = "Couldn’t refresh. Showing the last loaded connectors."
            awaitText(message)
            val feedback =
                compose.onNodeWithText(message).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(viewport.bottom - feedback.bottom in 7.dp..23.dp)
            assertEquals(viewport, list.getUnclippedBoundsInRoot())
        }

    private fun awaitText(text: String) = compose.waitUntilAtLeastOneExists(hasText(text), 10_000)

    private fun awaitPermissionSave(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        writeCount: Int,
        mode: String,
    ) {
        compose.waitUntil("$mode save settled", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            fixture.firewallWrites.size >= writeCount &&
                model.uiState.value.permissionSave != ConnectorPermissionSave.Saving
        }
        assertEquals(ConnectorPermissionSave.Idle, model.uiState.value.permissionSave)
        assertEquals(writeCount, fixture.firewallWrites.size)
        assertEquals(JsonPrimitive(mode), fixture.firewallWrites.last()["mode"])
    }

    private fun withEditor(
        slug: String = CONNECTOR_CALENDAR,
        categorized: Boolean = true,
        dark: Boolean = false,
        wide: Boolean = false,
        restoration: StateRestorationTester? = null,
        animationScale: Float = 1f,
        configure: (ConnectorApiFixture) -> Unit = {},
        verify: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture().use { fixture ->
            if (categorized) {
                fixture.firewallPermissionCategories =
                    Json.parseToJsonElement(
                            """{"categories":{"读取日历与日程":"Calendar"},"displayOrder":["Calendar"]}""",
                        )
                        .jsonObject
            }
            configure(fixture)
            val store = ViewModelStore()
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        store,
                        viewModelFactory {
                            initializer {
                                ConnectorModel(fixture.service, { true }) {
                                    throw AssertionError(it)
                                }
                            }
                        },
                    )[ConnectorModel::class]
            }
            val job = model.viewModelScope.coroutineContext.job
            val scale = mutableFloatStateOf(animationScale)
            try {
                val content: @Composable () -> Unit = {
                    OkouTheme(dark) {
                        CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                            if (wide) {
                                WorkspaceHubStandalone(
                                    initialType = WorkspaceSearchType.Connectors,
                                    connectors = model,
                                    listWidth = 400,
                                    onClose = {},
                                )
                            } else {
                                DirectConnectorDetailScreen(model, slug) {}
                            }
                        }
                    }
                }
                if (restoration == null) compose.setContent(content)
                else restoration.setContent(content)
                if (!wide) {
                    awaitText("Permissions")
                    compose.onNodeWithText("Permissions").performScrollTo().performClick()
                }
                verify(fixture, model)
            } finally {
                compose.activityRule.scenario.close()
                compose.runOnUiThread { store.clear() }
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    job.isCompleted
                }
            }
        }
    }
}
