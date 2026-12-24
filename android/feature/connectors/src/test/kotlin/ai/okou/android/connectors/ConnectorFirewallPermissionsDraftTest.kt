package ai.okou.android.connectors

import ai.okou.android.connectors.ConnectorFirewallChoice.AllowAlways
import ai.okou.android.connectors.ConnectorFirewallChoice.AllowHour
import ai.okou.android.connectors.ConnectorFirewallChoice.Deny
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import org.junit.Assert.*
import org.junit.Test

class ConnectorFirewallPermissionsDraftTest {
    private val now = Instant.parse("2026-12-10T00:00:00Z")
    private val catalog =
        ConnectorPermissionCatalog(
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
                label = "Gmail",
                icon = null,
                permissions =
                    listOf("trash_message", "create_filter").map { ConnectorPermission(it, null) },
                categories = null,
                displayOrder = emptyList(),
                permissionDefault = ConnectorFirewallPolicy.Deny,
                unknownPolicy = ConnectorFirewallPolicy.Deny,
                overrides = emptyMap(),
                supportsUnknownEndpoints = false,
            )
        assertFalse(tools.supports(OTHER_CONNECTOR_ENDPOINTS))
        val grants =
            mapOf("create_filter" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, null))
        val draft =
            ConnectorFirewallDraft(resetPending = true).stage(listOf("trash_message"), AllowHour)
        val plan = draft.savePlan(tools, grants, now)
        assertEquals(
            ConnectorFirewallSavePlan(
                true,
                mapOf("trash_message" to AllowHour),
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

    private fun timedReadGrant() =
        mapOf(
            "events_read" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, now + 1.hours),
        )

    @Test
    fun savingOneRuleLeavesUntouchedTimersOutOfPatch() {
        val grants = timedReadGrant()
        for ((key, choice) in listOf("events_write" to Deny, "events_read" to AllowAlways)) {
            val edited = ConnectorFirewallDraft().stage(listOf(key), choice)
            assertEquals(
                key,
                ConnectorFirewallSavePlan(false, mapOf(key to choice)),
                edited.savePlan(catalog, grants, now),
            )
        }
    }

    @Test
    fun revertingToPermanentDefaultOrConfirmedRuleMakesTheDraftClean() {
        val draft =
            ConnectorFirewallDraft()
                .stage(listOf("events_read"), AllowHour)
                .stage(listOf("events_read"), AllowAlways)
        assertNull(draft.savePlan(catalog, emptyMap(), now))
        assertFalse(draft.canReset(catalog, emptyMap()))
    }

    @Test
    fun resetClearsRedundantGrantsAndAllowsNewTimedAndUnknownRules() {
        val grants =
            mapOf(
                "events_read" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, null),
                OTHER_CONNECTOR_ENDPOINTS to
                    ConnectorPermissionGrant(ConnectorFirewallPolicy.Deny, null),
            )
        assertTrue(ConnectorFirewallDraft().canReset(catalog, grants))
        val reset = ConnectorFirewallDraft(resetPending = true)
        assertEquals(
            ConnectorFirewallSavePlan(true, emptyMap()),
            reset.savePlan(catalog, grants, now),
        )
        val edit =
            reset
                .stage(listOf("events_read"), AllowHour)
                .stage(listOf(OTHER_CONNECTOR_ENDPOINTS), AllowAlways)
        assertEquals(
            ConnectorFirewallSavePlan(
                true,
                mapOf(
                    "events_read" to AllowHour,
                    OTHER_CONNECTOR_ENDPOINTS to AllowAlways,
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
        val draft = ConnectorFirewallDraft()
        assertEquals(
            ConnectorFirewallRule(ConnectorFirewallPolicy.Allow, expiry),
            draft.rule(catalog, grants, "events_write", now),
        )
        assertEquals(
            ConnectorFirewallRule(ConnectorFirewallPolicy.Ask),
            draft.rule(catalog, grants, "events_write", expiry),
        )
        assertNull(draft.savePlan(catalog, grants, expiry))
        assertTrue(draft.canReset(catalog, grants))
        val reset = ConnectorFirewallDraft(resetPending = true).prune(catalog, grants, expiry)
        assertEquals(
            ConnectorFirewallSavePlan(true, emptyMap()),
            reset.savePlan(catalog, grants, expiry),
        )
    }

    @Test
    fun pruneDropsRevertedRuleWithoutHidingConcurrentBaselineChange() {
        val grants =
            mapOf(
                "events_read" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Allow, null),
            )
        val draft =
            ConnectorFirewallDraft()
                .stage(listOf("events_read"), Deny)
                .stage(listOf("events_write"), Deny)
                .stage(listOf("events_read"), AllowAlways)
                .prune(catalog, grants, now)
        assertEquals(mapOf("events_write" to Deny), draft.edits)
        val updated = timedReadGrant()
        assertEquals(
            ConnectorFirewallRule(ConnectorFirewallPolicy.Allow, now + 1.hours),
            draft.rule(catalog, updated, "events_read", now),
        )
        assertEquals(
            ConnectorFirewallSavePlan(false, mapOf("events_write" to Deny)),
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
            ConnectorFirewallDraft(resetPending = true)
                .stage(listOf("events_write"), AllowAlways)
                .prune(catalog, grants, now)
        assertEquals(ConnectorFirewallDraft(), draft)
    }

    @Test
    fun colonDelimiterTakesPrecedenceOverUnderscoreWhenSortingPermissions() {
        val mixed =
            ConnectorPermissionCatalog(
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
