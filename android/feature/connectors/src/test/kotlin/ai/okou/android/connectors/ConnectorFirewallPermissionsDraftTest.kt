package ai.okou.android.connectors

import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorFirewallPermissionsDraftTest {
    private val now = Instant.parse("2026-12-10T00:00:00Z")
    private val catalog =
        ConnectorPermissionCatalog(
            target = ConnectorPermissionTarget("example", ConnectorPermissionScope.Http),
            label = "Example",
            icon = null,
            permissions =
                listOf("events_write", "events_read", "other:get", "calendar:delete").map {
                    ConnectorPermission(it, null)
                },
            categories =
                mapOf(
                    "events_read" to "Events",
                    "events_write" to "Events",
                    "calendar:delete" to "Calendars",
                    "other:get" to "Omitted",
                ),
            displayOrder = listOf("Calendars", "Empty", "Events"),
            permissionDefault = ConnectorFirewallPolicy.Ask,
            unknownPolicy = ConnectorFirewallPolicy.Deny,
            overrides = mapOf("events_read" to ConnectorFirewallPolicy.Allow),
        )

    @Test
    fun toolResetOnlySavesNewExceptions() {
        val tools =
            ConnectorPermissionCatalog(
                target = ConnectorPermissionTarget("example", ConnectorPermissionScope.Tool),
                label = "Gmail",
                icon = null,
                permissions =
                    listOf("trash_message", "create_filter").map { ConnectorPermission(it, null) },
                categories = null,
                displayOrder = emptyList(),
                permissionDefault = ConnectorFirewallPolicy.Deny,
                unknownPolicy = ConnectorFirewallPolicy.Deny,
                overrides = emptyMap(),
            )
        assertFalse(tools.supports(OTHER_CONNECTOR_ENDPOINTS))
        val grants =
            mapOf("create_filter" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, null))
        val draft =
            ConnectorFirewallDraft(target = catalog.target, resetPending = true)
                .stage(listOf("trash_message"), ConnectorFirewallChoice.AllowHour)
        assertNull(draft.savePlan(tools, grants, now))
        val plan = draft.copy(target = tools.target).savePlan(tools, grants, now)
        assertEquals(
            ConnectorFirewallSavePlan(
                true,
                mapOf("trash_message" to ConnectorFirewallChoice.AllowHour),
            ),
            plan,
        )
    }

    @Test
    fun groupsKeepUnmappedPermissionsAndSortReadBeforeWrite() {
        val groups = checkNotNull(catalog.groups)
        assertEquals(listOf("Calendars", "Events", null), groups.map { it.category })
        assertEquals(
            listOf(
                listOf("calendar:delete"),
                listOf("events_read", "events_write"),
                listOf("other:get"),
            ),
            groups.map { group -> group.permissions.map { it.name } },
        )
    }

    @Test
    fun savingOneRuleLeavesUntouchedTimersOutOfPatch() {
        val grants =
            mapOf(
                "events_read" to
                    ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, now + 1.hours),
            )
        val edited =
            ConnectorFirewallDraft(target = catalog.target)
                .stage(listOf("events_write"), ConnectorFirewallChoice.Deny)
        assertEquals(
            ConnectorFirewallSavePlan(false, mapOf("events_write" to ConnectorFirewallChoice.Deny)),
            edited.savePlan(catalog, grants, now),
        )
        assertEquals(
            ConnectorFirewallSavePlan(
                false,
                mapOf("events_read" to ConnectorFirewallChoice.AllowAlways),
            ),
            ConnectorFirewallDraft(target = catalog.target)
                .stage(listOf("events_read"), ConnectorFirewallChoice.AllowAlways)
                .savePlan(catalog, grants, now),
        )
    }

    @Test
    fun revertingToPermanentDefaultOrConfirmedRuleMakesTheDraftClean() {
        val draft =
            ConnectorFirewallDraft(target = catalog.target)
                .stage(listOf("events_read"), ConnectorFirewallChoice.AllowHour)
                .stage(listOf("events_read"), ConnectorFirewallChoice.AllowAlways)
        assertNull(draft.savePlan(catalog, emptyMap(), now))
        assertFalse(draft.canReset(catalog, emptyMap(), now))
    }

    @Test
    fun resetClearsRedundantGrantsAndAllowsNewTimedAndUnknownRules() {
        val grants =
            mapOf(
                "events_read" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, null),
                OTHER_CONNECTOR_ENDPOINTS to
                    ConnectorPermissionGrant(ConnectorFirewallPolicy.Deny, null),
            )
        assertTrue(ConnectorFirewallDraft(target = catalog.target).canReset(catalog, grants, now))
        val reset = ConnectorFirewallDraft(target = catalog.target, resetPending = true)
        assertEquals(
            ConnectorFirewallSavePlan(true, emptyMap()),
            reset.savePlan(catalog, grants, now),
        )
        val edit =
            reset
                .stage(listOf("events_read"), ConnectorFirewallChoice.AllowHour)
                .stage(listOf(OTHER_CONNECTOR_ENDPOINTS), ConnectorFirewallChoice.AllowAlways)
        assertEquals(
            ConnectorFirewallSavePlan(
                true,
                mapOf(
                    "events_read" to ConnectorFirewallChoice.AllowHour,
                    OTHER_CONNECTOR_ENDPOINTS to ConnectorFirewallChoice.AllowAlways,
                ),
            ),
            edit.savePlan(catalog, grants, now),
        )
    }

    @Test
    fun expiringRuleFallsBackToItsDefaultWithoutAnEdit() {
        val expiry = now + 1.hours
        val grants =
            mapOf(
                "events_write" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, expiry),
            )
        val draft = ConnectorFirewallDraft(target = catalog.target)
        assertEquals(
            ConnectorFirewallRule(ConnectorFirewallPolicy.Allow, expiry),
            draft.rule(catalog, grants, "events_write", now),
        )
        assertEquals(
            ConnectorFirewallRule(ConnectorFirewallPolicy.Ask),
            draft.rule(catalog, grants, "events_write", expiry),
        )
        assertNull(draft.savePlan(catalog, grants, expiry))
    }

    @Test
    fun pruneDropsRevertedRuleWithoutHidingConcurrentBaselineChange() {
        val grants =
            mapOf(
                "events_read" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, null),
            )
        val draft =
            ConnectorFirewallDraft(target = catalog.target)
                .stage(listOf("events_read"), ConnectorFirewallChoice.Deny)
                .stage(listOf("events_write"), ConnectorFirewallChoice.Deny)
                .stage(listOf("events_read"), ConnectorFirewallChoice.AllowAlways)
                .prune(catalog, grants, now)
        assertEquals(mapOf("events_write" to ConnectorFirewallChoice.Deny), draft.edits)
        val updated =
            mapOf(
                "events_read" to
                    ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, now + 1.hours),
            )
        assertEquals(
            ConnectorFirewallRule(ConnectorFirewallPolicy.Allow, now + 1.hours),
            draft.rule(catalog, updated, "events_read", now),
        )
        assertEquals(
            ConnectorFirewallSavePlan(false, mapOf("events_write" to ConnectorFirewallChoice.Deny)),
            draft.savePlan(catalog, updated, now),
        )
    }

    @Test
    fun pruneAfterResetRestoresCleanDraftWhenMatchingConfirmedGrants() {
        val grants =
            mapOf(
                "events_write" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, null),
            )
        val draft =
            ConnectorFirewallDraft(target = catalog.target, resetPending = true)
                .stage(listOf("events_write"), ConnectorFirewallChoice.AllowAlways)
                .prune(catalog, grants, now)
        assertEquals(ConnectorFirewallDraft(), draft)
    }

    @Test
    fun colonDelimiterTakesPrecedenceOverUnderscoreWhenSortingPermissions() {
        val mixed =
            ConnectorPermissionCatalog(
                target = catalog.target,
                label = "Mixed",
                icon = null,
                permissions =
                    listOf(
                            "activity:write",
                            "activity:read_all",
                            "activity:read",
                            "issues:write",
                            "issues:delete_comment",
                            "issues:read",
                        )
                        .map { ConnectorPermission(it, null) },
                categories = null,
                displayOrder = emptyList(),
                permissionDefault = ConnectorFirewallPolicy.Ask,
                unknownPolicy = ConnectorFirewallPolicy.Deny,
                overrides = emptyMap(),
            )
        assertEquals(
            listOf(
                "activity:read",
                "activity:read_all",
                "activity:write",
                "issues:read",
                "issues:delete_comment",
                "issues:write",
            ),
            mixed.permissions.map { it.name },
        )
    }
}
