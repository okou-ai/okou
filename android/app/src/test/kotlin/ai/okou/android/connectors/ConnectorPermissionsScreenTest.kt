package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.connectors.ConnectorPermissionSave as PermissionSave
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import java.util.concurrent.CountDownLatch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val CAL_READ = "读取日历与日程"
private const val CAL_WRITE = "创建和更新日程"
private const val CONNECT_PROMPT = "Connect an account to edit these permissions."
private const val PERMS_LIST = "connector-permissions-list"

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorPermissionsScreenTest : ActivityComposeFixture() {
    private fun click(vararg labels: String) = labels.forEach { text(it).performClick() }

    private fun awaitClick(label: String) {
        compose.awaitNode(hasText(label)).performClick()
    }

    private fun assertOtherUntouched(model: ConnectorModel) = onIdle {
        assertTrue(OTHER_CONNECTOR_ENDPOINTS !in model.uiState.value.permissionDraft.edits)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp", fontScale = 1.5f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun permissionSearchEnablesInPlaceWhenTheCatalogArrives() {
        val release = CountDownLatch(1)
        releaseLatches(release) {
            withEditor(animationScale = 0f, configure = { it.firewallCatalogGate = release }) {
                fixture,
                _ ->
                compose.awaitNode(hasContentDescription("Loading permissions…"))
                val search = desc("Search permissions")
                val before = search.assertIsNotEnabled().bounds()
                val footer = compose.awaitNode(hasTestTag("connector-permissions-footer"))
                val footerBefore = footer.assertIsDisplayed().bounds()
                val scope = unmergedTag("connector-permissions-scope")
                val scopeBefore = scope.displayedBounds()
                val note = "Applies to all accounts and chats for this connector in this workspace."
                assertMissing(note, "Reset", "Cancel", "Apply")
                release.signalAndAwait { compose.waitText("Calendar") }
                assertEquals(before, search.assertIsEnabled().bounds())
                val noteBounds = text(note).displayedBounds()
                assertTrue(
                    "Expected a wrapped scope note taller than 48 dp, got $noteBounds",
                    noteBounds.height > 48.dp,
                )
                assertEquals(scopeBefore, scope.displayedBounds())
                assertEquals(footerBefore, footer.bounds())
                text("Apply").assertIsDisplayed().assertIsNotEnabled()
                assertTrue(fixture.firewallWrites.isEmpty())
            }
        }
    }

    @Test
    fun categoryBatchDoesNotChangeOtherEndpointsAndSearchMatchesDescription() =
        withEditor { fixture, model ->
            compose.waitText("Calendar")
            val topBarBounds = tag("connector-permissions-top-bar").bounds()
            val searchBounds = desc("Search permissions").bounds()
            val message =
                "Expected 12dp top padding above permissions search bar, got ${searchBounds.top - topBarBounds.bottom}"
            assertTrue(message, searchBounds.top - topBarBounds.bottom in 11.5.dp..12.5.dp)
            assertMissing(CAL_READ)
            desc("Change policies for Calendar").performClick()
            click("Allow for 1 hour")
            text("Apply").assertIsEnabled()
            assertDisplayed("Other endpoints")
            assertOtherUntouched(model)
            desc("Search permissions").performTextReplacement("Read saved")
            compose.waitText(CAL_READ)
            assertMissing("Calendar", CAL_WRITE)
            click("Cancel")
            compose.waitText("Discard unsaved changes?")
            assertTrue(fixture.firewallWrites.isEmpty())
            click("Discard")
            assertMissing("Apply")
        }

    @Test
    fun matchingGrantKeepsPermissionsOpenWhenDiscardArrivesBeforeTheNextFrame() =
        withEditor(categorized = false) { fixture, model ->
            awaitClick(CAL_READ)
            compose.popupItem("Deny").performClick()
            click("Cancel")
            val discard = compose.dialogButton("Discard").clickAction()

            fixture.setFirewallGrant(CONNECTOR_CALENDAR, CAL_READ, "deny")
            compose.runWithManualClock {
                onIdle { model.resume() }
                waitMainIdle {
                    model.uiState.value.confirmedPermissionGrants?.get(CAL_READ)?.policy ==
                        ConnectorFirewallPolicy.Deny
                }
                onIdle { assertTrue(discard()) }
            }

            assertMissing("Discard unsaved changes?")
            text("Apply").assertIsNotEnabled()
            assertTrue(fixture.firewallWrites.isEmpty())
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
            val page = unmergedTag("connector-permissions-screen")
            val initial = page.bounds()
            click("Cancel")
            compose.waitText("Discard unsaved changes?")
            compose.runWithManualClock {
                click("Discard")
                advance(200)
                assertTrue(model.uiState.value.permissionDraft.edits.isEmpty())
                assertMissing("Apply")
                if (animationScale == 0f) {
                    page.assertDoesNotExist()
                } else {
                    val left = page.bounds().left
                    assertTrue(left > initial.left && left < initial.right)
                    unmergedText(choice).assertExists()
                    node(
                            hasClickAction() and hasAnyDescendant(hasText("Apply")),
                            useUnmergedTree = true,
                        )
                        .assertIsEnabled()
                }
            }
            text("Permissions").scrollAndClick()
            compose.awaitNode(hasText("Apply")).assertIsNotEnabled()
            compose.onNode(hasText(CAL_READ) and hasText("Ask every time")).assertIsDisplayed()
            assertTrue(fixture.firewallWrites.isEmpty())
        }

    @Test
    @Config(fontScale = 2f, qualifiers = "en-rUS-w320dp-h450dp-night")
    fun shortDarkWindowAtLargeTypeKeepsSearchAndOverflowReachable() {
        withEditor(dark = true) { _, _ ->
            compose.waitText("Calendar")
            desc("Search permissions").assertIsDisplayed()
            tag(PERMS_LIST).performScrollToNode(hasText("Apply"))
            val apply = text("Apply").assertIsDisplayed().assertIsNotEnabled()
            val applyConfig = apply.fetchSemanticsNode().config
            val diagnostic = "Idle disabled Apply must not advertise a pending live region"
            assertFalse(diagnostic, SemanticsProperties.LiveRegion in applyConfig)
            val message = "Idle disabled Apply must not remain focusable as a pending control"
            assertFalse(message, SemanticsActions.RequestFocus in applyConfig)
            tag(PERMS_LIST).performScrollToNode(hasText("Reset"))
            text("Reset").assertIsDisplayed().assertIsNotEnabled()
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
                val json =
                    """{"categories":{"calendars:read":"Calendar","calendars:write":"Calendar","events:read":"Events"},"displayOrder":["Calendar","Events"]}"""
                it.firewallPermissionCategories = parseJsonObject(json)
            },
        ) { _, _ ->
            awaitClick("Calendar")
            click("Events")
            fun row(label: String) = node(hasText(label) and hasClickAction()).assertIsDisplayed()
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
            compose.awaitNode(hasText("Apply")).assertIsEnabled()
            assertTrue(fixture.firewallWrites.isEmpty())
        }
    }

    @Test
    fun unconnectedServiceShowsReadOnlyDefaultsWithoutEditControls() =
        withEditor(slug = "gmail", categorized = false) { fixture, _ ->
            compose.waitText(CONNECT_PROMPT)
            assertDisplayed("读取邮件", "Other endpoints")
            assertTrue(hasAny(hasText("Ask every time")))
            assertMissing("Apply", "Cancel", "Reset")
            assertTrue(fixture.firewallReads.isEmpty())
        }

    @Test
    fun transientAccountReadFailureShowsLoadFailureWithoutRetryButton() = checkAccountFailure {
        it.failChatOverview = true
    }

    @Test
    fun deniedAccountReadsShowPermissionFailureInsteadOfConnectPrompt() =
        withEditor(categorized = false, configure = { it.denyAccountReads = true }) { _, _ ->
            compose.awaitNode(hasText("Couldn’t load permissions.")).assert(politeLiveRegion)
            assertMissing(CONNECT_PROMPT, "Apply")
            assertDisplayed(CAL_READ)
            assertMissing("Reset")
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
        checkAccountFailure {
            it.rejectOverviewStatus = 403
        }

    private fun checkAccountFailure(overview: (ConnectorApiFixture) -> Unit) =
        withEditor(
            categorized = false,
            configure = {
                it.failAccountReads = true
                it.accountRetryAfterSeconds = 0
                overview(it)
            },
        ) { _, _ ->
            compose.waitText("Couldn’t load")
            desc("Search permissions").assertIsDisplayed().assertIsNotEnabled()
            assertMissing("Couldn’t load permissions.", CONNECT_PROMPT, "Retry", "Apply")
            desc("Back").assertIsEnabled()
        }

    @Test
    fun timedGrantDisplaysRemainingDurationAndApplyingAndResettingUpdatesScreen() =
        withEditor(
            configure = {
                val expiresAt = Clock.System.now() + 2.hours
                it.setFirewallGrant(CONNECTOR_CALENDAR, CAL_READ, "allow", expiresAt)
            },
        ) { fixture, model ->
            compose.waitText("Calendar")
            assertMissing(CAL_READ)
            click("Calendar")
            compose.waitText(CAL_READ)
            node(hasText("Allowed · ", substring = true)).assertIsDisplayed()
            click("Other")
            awaitClick(CAL_WRITE)
            compose.popupItem("Deny").performClick()
            applyAndAwaitSave(fixture, model, 1, "patch")
            tag(PERMS_LIST).performScrollToNode(hasText("Reset"))
            text("Reset").assertEnabledAndClick()
            applyAndAwaitSave(fixture, model, 2, "replace")
            assertTrue(!hasAny(hasText("Allowed · ", substring = true)))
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
                waitMainIdle { model.uiState.value.permissionSave == PermissionSave.Failed }
                repeat(5) { nextFrameAndSettle() }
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
                .assert(politeLiveRegion)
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
            val feedback = compose.awaitNode(hasText(message)).displayedBounds()
            assertTrue(viewport.bottom - feedback.bottom in 7.dp..23.dp)
            assertEquals(viewport, list.bounds())
        }

    private fun applyAndAwaitSave(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        writeCount: Int,
        mode: String,
    ) {
        text("Apply").assertEnabledAndClick()
        waitMainIdle("$mode save settled") {
            fixture.firewallWrites.size >= writeCount &&
                model.uiState.value.permissionSave != PermissionSave.Saving
        }
        assertEquals(PermissionSave.Idle, model.uiState.value.permissionSave)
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
                    val json =
                        """{"categories":{"$CAL_READ":"Calendar"},"displayOrder":["Calendar"]}"""
                    fixture.firewallPermissionCategories = parseJsonObject(json)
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
            compose.awaitNode(hasText("Permissions")).scrollAndClick()
            verify(fixture, model)
        }
    }
}
