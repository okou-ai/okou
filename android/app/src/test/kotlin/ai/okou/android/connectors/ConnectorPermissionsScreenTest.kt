@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.chat.WorkspaceSearchType
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.job
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val CAL_READ = "读取日历与日程"
private const val CAL_WRITE = "创建和更新日程"
private const val CONNECT_PROMPT = "Connect an account to edit these permissions."
private const val PERMS_LIST = "connector-permissions-list"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class ConnectorPermissionsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun tag(name: String) = compose.onNodeWithTag(name)

    private fun desc(label: String) = compose.onNodeWithContentDescription(label)

    private fun click(vararg labels: String) = labels.forEach { text(it).performClick() }

    private fun shown(vararg labels: String) = labels.forEach { text(it).assertIsDisplayed() }

    private fun absent(vararg labels: String) = labels.forEach { text(it).assertDoesNotExist() }

    private fun await(label: String) = compose.waitUntilAtLeastOneExists(hasText(label), 10_000)

    private fun awaitClick(label: String) {
        await(label)
        text(label).performClick()
    }

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun SemanticsNodeInteraction.polite() {
        assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    private fun assertOtherUntouched(model: ConnectorModel) = compose.runOnIdle {
        assertTrue(OTHER_CONNECTOR_ENDPOINTS !in model.uiState.value.permissionDraft.edits)
    }

    @Test
    fun categoryBatchDoesNotChangeOtherEndpointsAndSearchMatchesDescription() =
        withEditor { fixture, model ->
            await("Calendar")
            absent(CAL_READ)
            desc("Change policies for Calendar").performClick()
            click("Allow for 1 hour")
            text("Apply").assertIsEnabled()
            shown("Other endpoints")
            assertOtherUntouched(model)
            desc("Search permissions").performTextReplacement("Read saved")
            await(CAL_READ)
            absent("Calendar", CAL_WRITE)
            click("Cancel")
            await("Discard unsaved changes?")
            assertTrue(fixture.firewallWrites.isEmpty())
            click("Discard")
            absent("Apply")
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h450dp-night")
    fun shortDarkWindowAtLargeTypeKeepsSearchAndOverflowReachable() {
        val originalScale = RuntimeEnvironment.getApplication().resources.configuration.fontScale
        RuntimeEnvironment.setFontScale(2f)
        try {
            compose.activityRule.scenario.recreate()
            withEditor(dark = true) { _, _ ->
                await("Calendar")
                desc("Search permissions").assertIsDisplayed()
                tag(PERMS_LIST).performScrollToNode(hasText("Apply"))
                text("Apply").assertIsDisplayed().assertIsNotEnabled()
                desc("More actions").performClick()
                text("Reset to defaults").assertIsDisplayed().assertIsNotEnabled()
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
                            """{"categories":{"calendars:read":"Calendar","calendars:write":"Calendar","events:read":"Events"},"displayOrder":["Calendar","Events"]}""",
                        )
                        .jsonObject
            },
        ) { _, _ ->
            awaitClick("Calendar")
            click("Events")
            fun row(label: String) =
                compose.onNode(hasText(label) and hasClickAction()).assertIsDisplayed()
            val first = row("calendars:read").bounds()
            val last = row("calendars:write").bounds()
            val heading = row("Events").bounds()
            assertTrue(last.top - first.bottom in 1.5.dp..2.5.dp)
            assertTrue(heading.top - last.bottom in 11.dp..13.dp)
            val _ = row("events:read")
        }

    @Test
    fun recreatingTheViewPreservesTheUnappliedDraft() {
        val restoration = StateRestorationTester(compose)
        withEditor(restoration = restoration) { fixture, _ ->
            await("Calendar")
            desc("Change policies for Calendar").performClick()
            click("Allow for 1 hour")
            restoration.emulateSavedInstanceStateRestore()
            await("Apply")
            text("Apply").assertIsEnabled()
            assertTrue(fixture.firewallWrites.isEmpty())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h900dp")
    fun directoryPermissionsPushesInsideTheWideDetailPane() =
        withEditor(wide = true) { _, _ ->
            val entry = "connector-$CONNECTOR_CALENDAR"
            compose.waitUntilAtLeastOneExists(hasTestTag(entry), 10_000)
            tag(entry).performClick()
            awaitClick("Permissions")
            await("Apply")
            tag("connector-directory").assertIsDisplayed()
            compose
                .onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasTestTag("connector-permissions-screen")),
                )
                .performClick()
            shown("Accounts")
            tag(entry).assertIsDisplayed()
        }

    @Test
    fun unconnectedServiceShowsReadOnlyDefaultsWithoutEditControls() =
        withEditor(slug = "gmail", categorized = false) { fixture, _ ->
            await(CONNECT_PROMPT)
            shown("读取邮件", "Other endpoints")
            assertTrue(
                compose.onAllNodesWithText("Ask each time").fetchSemanticsNodes().isNotEmpty(),
            )
            absent("Apply", "Cancel")
            desc("More actions").assertDoesNotExist()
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
            await("Couldn’t load")
            absent(CONNECT_PROMPT, "Retry", "Apply")
            desc("Back").assertIsEnabled()
        }

    @Test
    fun deniedAccountReadsShowPermissionFailureInsteadOfConnectPrompt() =
        withEditor(categorized = false, configure = { it.denyAccountReads = true }) { _, _ ->
            await("Couldn’t load permissions.")
            text("Couldn’t load permissions.").polite()
            absent(CONNECT_PROMPT, "Apply")
            shown(CAL_READ)
            desc("More actions").assertDoesNotExist()
        }

    @Test
    fun uncategorizedAllPermissionsExcludesOtherEndpointsAndEmptySearchCanClear() =
        withEditor(categorized = false) { _, model ->
            awaitClick("All permissions")
            click("Allow for 1 hour")
            text("Apply").assertIsEnabled()
            assertOtherUntouched(model)
            desc("Search permissions").performTextReplacement("no-matching-rule")
            awaitClick("Clear search")
            await("All permissions")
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
            await("Couldn’t load")
            absent("Couldn’t load permissions.", CONNECT_PROMPT, "Apply")
            desc("Back").assertIsEnabled()
        }

    @Test
    fun timedGrantDisplaysRemainingDurationAndApplyingAndResettingUpdatesScreen() =
        withEditor(
            categorized = true,
            configure = {
                it.setFirewallGrant(
                    CONNECTOR_CALENDAR,
                    CAL_READ,
                    "allow",
                    Clock.System.now() + 2.hours,
                )
            },
        ) { fixture, model ->
            await("Calendar")
            absent(CAL_READ)
            click("Calendar")
            await(CAL_READ)
            compose.onNode(hasText("Allowed · ", substring = true)).assertIsDisplayed()
            click("Other")
            awaitClick(CAL_WRITE)
            compose.onNode(hasText("Deny") and hasAnyAncestor(isPopup())).performClick()
            applyAndAwaitSave(fixture, model, 1, "patch")
            desc("More actions").performClick()
            text("Reset to defaults").assertIsEnabled().performClick()
            applyAndAwaitSave(fixture, model, 2, "replace")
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
            awaitClick(CAL_READ)
            click("Allow for 1 hour")
            val list = tag(PERMS_LIST)
            val apply = text("Apply").assertIsEnabled()
            val cancel = text("Cancel")
            val initialList = list.bounds()
            val initialApply = apply.bounds()
            val initialCancel = cancel.bounds()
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
                    assertEquals(initialApply, apply.bounds())
                    assertEquals(initialCancel, cancel.bounds())
                    list.bounds()
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            val settledList = list.bounds()
            assertEquals(initialList.top, settledList.top)
            assertTrue(settledList.bottom < initialList.bottom)
            if (animationScale == 0f) assertEquals(settledList, listDuringTransition)
            else {
                assertTrue(listDuringTransition.bottom < initialList.bottom)
                assertTrue(listDuringTransition.bottom > settledList.bottom)
            }
            text("Couldn’t confirm permissions. Your changes are kept.")
                .assertIsDisplayed()
                .polite()
            assertEquals(initialApply, apply.assertIsEnabled().bounds())
            assertEquals(initialCancel, cancel.bounds())
        }

    private fun assertBottomReadFeedback(dark: Boolean = false) =
        withEditor(dark = dark) { fixture, model ->
            await("Calendar")
            compose.waitUntil(10_000) {
                val state = model.uiState.value
                state.permissions.startedAt == null && state.permissionGrants.startedAt == null
            }
            val list = tag(PERMS_LIST)
            val viewport = list.bounds()
            fixture.failPermissionReads = true
            compose.runOnIdle { model.resume() }
            val message = "Couldn’t refresh. Showing the last loaded connectors."
            await(message)
            val feedback = text(message).assertIsDisplayed().bounds()
            assertTrue(viewport.bottom - feedback.bottom in 7.dp..23.dp)
            assertEquals(viewport, list.bounds())
        }

    private fun applyAndAwaitSave(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        writeCount: Int,
        mode: String,
    ) {
        text("Apply").assertIsEnabled().performClick()
        compose.waitUntil("$mode save settled", 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            fixture.firewallWrites.size >= writeCount &&
                model.uiState.value.permissionSave != ConnectorPermissionSave.Saving
        }
        assertEquals(ConnectorPermissionSave.Idle, model.uiState.value.permissionSave)
        assertEquals(writeCount, fixture.firewallWrites.size)
        assertEquals(JsonPrimitive(mode), fixture.firewallWrites.last()["mode"])
        text("Apply").assertIsNotEnabled()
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
                            """{"categories":{"$CAL_READ":"Calendar"},"displayOrder":["Calendar"]}""",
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
                            if (wide)
                                WorkspaceHubStandalone(
                                    WorkspaceSearchType.Connectors,
                                    connectors = model,
                                    listWidth = 400,
                                    onClose = {},
                                )
                            else DirectConnectorDetailScreen(model, slug) {}
                        }
                    }
                }
                if (restoration == null) compose.setContent(content)
                else restoration.setContent(content)
                if (!wide) {
                    await("Permissions")
                    text("Permissions").performScrollTo().performClick()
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
