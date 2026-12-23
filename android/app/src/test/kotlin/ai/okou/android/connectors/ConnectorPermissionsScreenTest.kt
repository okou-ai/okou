package ai.okou.android.connectors

import ai.okou.android.*
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

    private fun awaitClick(label: String) {
        compose.waitText(label)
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
            compose.waitText("Calendar")
            val topBarBounds = tag("connector-permissions-top-bar").bounds()
            val searchBounds = desc("Search permissions").bounds()
            assertTrue(
                "Expected 12dp top padding above permissions search bar, got ${searchBounds.top - topBarBounds.bottom}",
                searchBounds.top - topBarBounds.bottom in 11.5.dp..12.5.dp,
            )
            absent(CAL_READ)
            desc("Change policies for Calendar").performClick()
            click("Allow for 1 hour")
            text("Apply").assertIsEnabled()
            shown("Other endpoints")
            assertOtherUntouched(model)
            desc("Search permissions").performTextReplacement("Read saved")
            compose.waitText(CAL_READ)
            absent("Calendar", CAL_WRITE)
            click("Cancel")
            compose.waitText("Discard unsaved changes?")
            assertTrue(fixture.firewallWrites.isEmpty())
            click("Discard")
            absent("Apply")
        }

    @Test fun discardKeepsTheEditedPolicyAndApplyVisibleDuringPop() = assertDiscardExit(1f)

    @Test fun discardAtZeroMotionReturnsDirectlyToDetails() = assertDiscardExit(0f)

    private fun assertDiscardExit(animationScale: Float) =
        withEditor(categorized = false, animationScale = animationScale) { fixture, model ->
            val choice = "Allow for 1 hour"
            awaitClick(CAL_READ)
            click(choice)
            compose.onNode(hasText(CAL_READ) and hasText(choice)).assertIsDisplayed()
            text("Apply").assertIsEnabled()
            val page = compose.onNodeWithTag("connector-permissions-screen", useUnmergedTree = true)
            val initial = page.bounds()
            click("Cancel")
            compose.waitText("Discard unsaved changes?")

            compose.runWithManualClock {
                click("Discard")
                compose.mainClock.advanceTimeBy(80)
                assertTrue(model.uiState.value.permissionDraft.edits.isEmpty())
                absent("Apply")
                if (animationScale == 0f) {
                    page.assertDoesNotExist()
                } else {
                    val left = page.bounds().left
                    assertTrue(left > initial.left && left < initial.right)
                    compose.onNodeWithText(choice, useUnmergedTree = true).assertExists()
                    compose
                        .onNode(
                            hasClickAction() and hasAnyDescendant(hasText("Apply")),
                            useUnmergedTree = true,
                        )
                        .assertIsEnabled()
                }
            }

            text("Permissions").performScrollTo().performClick()
            compose.waitText("Apply")
            text("Apply").assertIsNotEnabled()
            compose.onNode(hasText(CAL_READ) and hasText("Ask each time")).assertIsDisplayed()
            assertTrue(fixture.firewallWrites.isEmpty())
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h450dp-night")
    fun shortDarkWindowAtLargeTypeKeepsSearchAndOverflowReachable() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            withEditor(dark = true) { _, _ ->
                compose.waitText("Calendar")
                desc("Search permissions").assertIsDisplayed()
                tag(PERMS_LIST).performScrollToNode(hasText("Apply"))
                val apply = text("Apply").assertIsDisplayed().assertIsNotEnabled()
                val applyConfig = apply.fetchSemanticsNode().config
                assertFalse(
                    "Idle disabled Apply must not advertise a pending live region",
                    SemanticsProperties.LiveRegion in applyConfig,
                )
                assertFalse(
                    "Idle disabled Apply must not remain focusable as a pending control",
                    SemanticsActions.RequestFocus in applyConfig,
                )
                desc("More actions").performClick()
                text("Reset to defaults").assertIsDisplayed().assertIsNotEnabled()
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
            compose.waitText("Calendar")
            desc("Change policies for Calendar").performClick()
            click("Allow for 1 hour")
            restoration.emulateSavedInstanceStateRestore()
            compose.waitText("Apply")
            text("Apply").assertIsEnabled()
            assertTrue(fixture.firewallWrites.isEmpty())
        }
    }

    @Test
    fun unconnectedServiceShowsReadOnlyDefaultsWithoutEditControls() =
        withEditor(slug = "gmail", categorized = false) { fixture, _ ->
            compose.waitText(CONNECT_PROMPT)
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
            compose.waitText("Couldn’t load")
            absent(CONNECT_PROMPT, "Retry", "Apply")
            desc("Back").assertIsEnabled()
        }

    @Test
    fun deniedAccountReadsShowPermissionFailureInsteadOfConnectPrompt() =
        withEditor(categorized = false, configure = { it.denyAccountReads = true }) { _, _ ->
            compose.waitText("Couldn’t load permissions.")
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
            compose.waitText("All permissions")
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
            compose.waitText("Couldn’t load")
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
            compose.waitText("Calendar")
            absent(CAL_READ)
            click("Calendar")
            compose.waitText(CAL_READ)
            compose.onNode(hasText("Allowed · ", substring = true)).assertIsDisplayed()
            click("Other")
            awaitClick(CAL_WRITE)
            compose.popupItem("Deny").performClick()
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
            val listDuringTransition = compose.runWithManualClockResult {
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
            compose.waitText("Calendar")
            compose.waitUntil(10_000) {
                val state = model.uiState.value
                state.permissions.startedAt == null && state.permissionGrants.startedAt == null
            }
            val list = tag(PERMS_LIST)
            val viewport = list.bounds()
            fixture.failPermissionReads = true
            compose.runOnIdle { model.resume() }
            val message = "Couldn’t refresh. Showing the last loaded connectors."
            compose.waitText(message)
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
        restoration: StateRestorationTester? = null,
        animationScale: Float = 1f,
        configure: (ConnectorApiFixture) -> Unit = {},
        verify: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        val scale = mutableFloatStateOf(animationScale)
        compose.withConnectorHost(
            dark = dark,
            configure = { fixture ->
                if (categorized) {
                    fixture.firewallPermissionCategories =
                        Json.parseToJsonElement(
                                """{"categories":{"$CAL_READ":"Calendar"},"displayOrder":["Calendar"]}""",
                            )
                            .jsonObject
                }
                configure(fixture)
            },
            restoration = restoration,
            content = { model ->
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    DirectConnectorDetailScreen(model, slug) {}
                }
            },
        ) { fixture, model ->
            compose.waitText("Permissions")
            text("Permissions").performScrollTo().performClick()
            verify(fixture, model)
        }
    }
}
