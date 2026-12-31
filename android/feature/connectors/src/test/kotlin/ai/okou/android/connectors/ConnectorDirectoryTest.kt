package ai.okou.android.connectors

import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.api.generated.connectors.ConnectorSyncPageAccounts
import ai.okou.android.api.generated.connectors.ConnectorSyncPageAccountsUpsertsItem
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissions
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissionsUpsertsItem
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissionsUpsertsItemAction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ConnectorDirectoryTest : ConnectorModelTestFixture() {
    private val initial =
        ConnectorSyncPage(
            "user",
            "org",
            ConnectorSyncPageAccounts(
                2,
                true,
                emptyList(),
                listOf("first", "second").map {
                    ConnectorSyncPageAccountsUpsertsItem(
                        it,
                        "gitlab",
                        it,
                        null,
                        null,
                        null,
                        "api-token",
                        it == "first",
                        true,
                        "2025-01-01T00:00:00Z",
                        false,
                        null,
                        "2025-01-01",
                        "2025-01-01",
                    )
                },
            ),
            ConnectorSyncPagePermissions(
                1,
                true,
                emptyList(),
                listOf(
                    ConnectorSyncPagePermissionsUpsertsItem(
                        "rule",
                        "gitlab",
                        "read",
                        ConnectorSyncPagePermissionsUpsertsItemAction.DENY,
                        null,
                    ),
                ),
            ),
        )

    @Test
    fun openingKeepsSavedAccountsUntilSyncIsDisabled() =
        withSingleThreadMainModel { fixture, model ->
            model.pause()
            fixture.service.directory.install(initial)
            model.directoryChanged()
            model.setOpen(true)
            val gitlab = ConnectorTarget.Builtin("gitlab")
            assertEquals(2, model.uiState.value.connected.data?.get(gitlab)?.accounts?.size)
            fixture.service.directory.install(null)
            model.directoryChanged()
            assertTrue(model.uiState.value.connected.data.isNullOrEmpty())
        }

    @Test
    fun restoresAccountsAndReplaysPermissionResetIndependently() = runBlocking {
        val directory = ConnectorDirectory { accountsSince, permissionsSince ->
            assertEquals(2L, accountsSince)
            assertEquals(1L, permissionsSince)
            initial.copy(
                accounts = ConnectorSyncPageAccounts(3, false, listOf("first"), emptyList()),
                permissions = ConnectorSyncPagePermissions(5, true, emptyList(), emptyList()),
            )
        }
        directory.install(initial)
        assertFalse(directory.policies("gitlab")!!.getValue("second").enabled)
        assertEquals(
            ConnectorFirewallPolicy.Deny,
            directory.grants("gitlab")!!.getValue("read").policy,
        )
        val next = checkNotNull(directory.refresh("user", "org"))
        assertEquals(listOf("second"), next.accounts.upserts.map { it.id })
        assertTrue(directory.grants("gitlab")!!.isEmpty())
        assertTrue(next.accounts.reset && next.accounts.deletes.isEmpty())
    }

    @Test
    fun rejectsCrossWorkspaceAndBaselessDeltas() {
        assertThrows(IllegalArgumentException::class.java) {
            initial.copy(orgId = "other").applyingTo(initial)
        }
        assertThrows(IllegalArgumentException::class.java) {
            initial.copy(accounts = initial.accounts.copy(reset = false)).applyingTo(null)
        }
    }
}
