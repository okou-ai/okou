package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.api.generated.connectors.ConnectorSyncPage
import ai.okou.android.api.generated.connectors.ConnectorSyncPageAccounts
import ai.okou.android.api.generated.connectors.ConnectorSyncPageAccountsUpsertsItem
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissions
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissionsUpsertsItem
import ai.okou.android.api.generated.connectors.ConnectorSyncPagePermissionsUpsertsItemAction
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlin.time.Duration.Companion.hours
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun openingKeepsSavedAccountsUntilTheDirectoryIsCleared() =
        withSingleThreadMainModel { fixture, model ->
            model.pause()
            fixture.service.directory.install(initial)
            model.directoryChanged()
            model.setOpen(true)
            val gitlab = ConnectorTarget.Builtin("gitlab")
            assertEquals(2, model.uiState.value.connected.data?.get(gitlab)?.accounts?.size)
            val catalog =
                model.uiState.value.connectorCatalog(ConnectorDirectoryScope.Connected, null, "")
            assertTrue(catalog.pending)
            assertNull(catalog.sections)
            fixture.service.directory.install(null)
            model.directoryChanged()
            assertTrue(model.uiState.value.connected.data.isNullOrEmpty())
        }

    private fun savedCalendar(): ConnectorSyncPage {
        val row =
            initial.accounts.upserts
                .first()
                .copy(
                    id = CONNECTOR_CALENDAR_SECONDARY,
                    connectorSlug = CONNECTOR_CALENDAR,
                )
        return initial.copy(accounts = initial.accounts.copy(upserts = listOf(row)))
    }

    private val acmeAccountId = "f76c160f-97b6-4e52-a2bb-026924f254b8"

    private fun ConnectorApiFixture.addConnectedAcme(): ConnectorTarget.Custom {
        val id = "10339436-aeed-463a-ad85-8d7a39b54aeb"
        addCustomConnector(FixtureCustomConnector(id, "_acme", "Acme"))
        addCustomAccount(acmeAccountId, id)
        return ConnectorTarget.Custom(id)
    }

    @Test
    fun savedServicesStayVisibleAsOverviewAndCustomDefinitionsArrive() =
        withSingleThreadMainModel { fixture, model ->
            fixture.service.directory.install(savedCalendar())
            val target = fixture.addConnectedAcme()
            withLatch({ fixture.customConnectorsReplyGate = it }) { definitions ->
                withLatch({ fixture.overviewReplyGate = it }) { overview ->
                    model.setOpen(true)
                    val saved = model.await { it.browse.data != null }
                    val all = saved.connectorCatalog(ConnectorDirectoryScope.All, null, "")
                    val sections = checkNotNull(all.sections)
                    val calendar = sections.connected.single()
                    assertEquals("Google Calendar", calendar.name)
                    assertNotNull(calendar.icon)
                    assertFalse(sections.discover.any { it.slug == CONNECTOR_CALENDAR })

                    overview.countDown()
                    val branded = model.await { it.connected.confirmedAt != null }
                    assertNotNull(branded.connected.data?.get(target))
                    assertNull(branded.customConnectors.data)
                    for (scope in
                        listOf(ConnectorDirectoryScope.All, ConnectorDirectoryScope.Connected)) {
                        for (state in listOf(saved, branded)) {
                            val catalog = state.connectorCatalog(scope, null, "")
                            assertTrue(catalog.pending)
                            assertEquals(listOf(calendar), catalog.sections?.connected)
                        }
                    }

                    definitions.countDown()
                    val live = model.await { it.customConnectors.data != null }
                    val complete =
                        live.connectorCatalog(ConnectorDirectoryScope.Connected, null, "")
                    assertFalse(complete.pending)
                    assertEquals(
                        listOf("Acme", "Google Calendar"),
                        complete.sections?.connected?.map { it.name },
                    )
                }
            }
        }

    @Test
    fun savedAccountNameMatchesEvenWhenDiscoveryReturnsNoServiceForTheKeyword() =
        withSingleThreadMainModel { fixture, model ->
            fixture.service.directory.install(savedCalendar())
            withLatch({ fixture.overviewReplyGate = it }) {
                val query = "first"
                val filter = checkNotNull(ConnectorBrowseFilter.of(query, null))
                model.setOpen(true)
                model.setFilter(filter)
                val state = model.await {
                    it.browse.data != null &&
                        it.customConnectors.data != null &&
                        it.matches?.entries?.data != null
                }
                assertTrue(checkNotNull(state.matches?.entries?.data).entries.isEmpty())
                val result = state.connectorCatalog(ConnectorDirectoryScope.All, filter, query)
                assertTrue(result.pending)
                assertEquals("Google Calendar", result.sections?.connected?.single()?.name)
            }
        }

    @Test
    fun mixedResultsKeepLocalAndServerMatchesInTheirOwnGroups() =
        withSingleThreadMainModel { fixture, model ->
            fixture.addConnectedAcme()
            fixture.setAccountName(acmeAccountId, "Google reports")
            fun add(id: Int, slug: String, name: String) {
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        "52000000-0000-4000-8000-00000000000$id",
                        slug,
                        name,
                        prefixTemplates = listOf("https://google.example.com"),
                    ),
                )
            }
            add(1, "_billing", "Billing")
            add(2, "_work", "atlas")
            add(3, "_home", "Atlas")
            fixture.addCustomConnector(
                FixtureCustomConnector(
                    "52000000-0000-4000-8000-000000000004",
                    "_feishu",
                    "Google Sync",
                    authMode = "oauth",
                    providerAdapter = "feishu",
                ),
            )
            model.setOpen(true)
            val ready = model.await {
                it.browse.data != null &&
                    it.customConnectors.data != null &&
                    it.connected.confirmedAt != null
            }
            val all =
                checkNotNull(ready.connectorCatalog(ConnectorDirectoryScope.All, null, "").sections)
            assertEquals(
                listOf("_acme", CONNECTOR_CALENDAR, "slack"),
                all.connected.map { it.slug },
            )
            val unconnected = listOf("_work", "_home", "_billing")
            assertEquals(unconnected, all.custom.map { it.slug })
            assertEquals(listOf("gmail"), all.discover.map { it.slug })

            val query = "Google"
            val filter = checkNotNull(ConnectorBrowseFilter.of(query, null))
            model.setFilter(filter)
            val matched = model.await { it.matches?.entries?.data != null }
            val results =
                checkNotNull(
                    matched.connectorCatalog(ConnectorDirectoryScope.All, filter, query).sections,
                )
            assertEquals(listOf("_acme", CONNECTOR_CALENDAR), results.connected.map { it.slug })
            assertTrue(results.custom.isEmpty())
            assertEquals(unconnected + "google-drive", results.discover.map { it.slug })
            val custom =
                checkNotNull(
                    matched.connectorCatalog(ConnectorDirectoryScope.Custom, null, query).sections,
                )
            assertEquals(listOf("_acme") + unconnected, custom.discover.map { it.slug })
        }

    @Test
    fun openingAndRefreshingKeepsTheNewestAccountFirstEvenWhenAnotherIsDefault() =
        withSingleThreadMainModel { fixture, model ->
            fixture.selectDefaultAccount(CONNECTOR_CALENDAR_SECONDARY)
            model.checkAccountOrder(
                fixture,
                calendarTarget,
                listOf(CONNECTOR_CALENDAR_PRIMARY, CONNECTOR_CALENDAR_SECONDARY),
            )
        }

    @Test
    fun customAccountsStayInManagementOrderAcrossOverviewAndDetailReads() =
        withSingleThreadMainModel { fixture, model ->
            val target = fixture.addConnectedAcme()
            val older = "6addb932-91f8-4192-849e-3dbd7cb87af0"
            fixture.addCustomAccount(older, target.id, isDefault = false)
            model.checkAccountOrder(fixture, target, listOf(acmeAccountId, older))
        }

    private suspend fun ConnectorModel.checkAccountOrder(
        fixture: ConnectorApiFixture,
        target: ConnectorTarget,
        ids: List<String>,
    ) {
        setOpen(true)
        val directory = await { it.visibleConnected?.containsKey(target) == true }
        assertEquals(ids, directory.accountsFor(target).map { it.id })

        select(target)
        val opened = await { it.canChangeAccounts }
        assertEquals(ids, opened.selectedAccountContent?.map { it.id })

        fixture.setAccountName(ids.first(), "Renamed")
        enterDirectoryTab(ConnectorDirectoryScope.Connected)
        val refreshed = await {
            it.selectedAccountContent?.any { row -> row.displayName == "Renamed" } == true
        }
        assertEquals(ids, refreshed.selectedAccountContent?.map { it.id })
        assertTrue(refreshed.canChangeAccounts)
    }

    @Test
    fun externalRenameUpdatesBothPanesAndSearchWithoutReplacingTheDraft() =
        withSingleThreadMainModel { fixture, model ->
            val target = fixture.addConnectedAcme()
            model.setOpen(true)
            model.await { it.visibleConnected?.containsKey(target) == true }
            model.select(target)
            val opened = model.await { it.detail.data != null && it.accounts.data != null }
            val old = checkNotNull(opened.accounts.data).single()
            model.openRename(old.id, "Acme")
            val editor = checkNotNull(model.renameEditor)
            editor.draft.input.setTextAndPlaceCursorAtEnd("My draft")

            val name = "West office"
            fixture.setAccountName(old.id, name)
            model.enterDirectoryTab(ConnectorDirectoryScope.Custom)
            val refreshed = model.await {
                it.visibleConnected?.get(target)?.accounts?.singleOrNull()?.displayName == name
            }
            val expected = listOf(old.copy(displayName = name))
            assertEquals(expected, refreshed.selectedAccountContent)
            assertEquals(expected, refreshed.directoryAccounts(target))
            assertEquals(expected, refreshed.accountsFor(target))
            assertTrue(refreshed.canChangeAccounts)
            assertEquals(opened.accounts.confirmedAt, refreshed.accounts.confirmedAt)
            assertEquals("My draft", model.renameEditor?.draft?.input?.text.toString())

            fun matchesName(state: ConnectorUiState, query: String) =
                state
                    .connectorCatalog(ConnectorDirectoryScope.Custom, null, query)
                    .sections
                    ?.containsTarget(target) == true
            val previousName = checkNotNull(old.displayName)
            assertTrue(matchesName(opened, previousName))
            assertTrue(matchesName(refreshed, name))
            assertFalse(matchesName(refreshed, previousName))
            model.pause()
            model.select(null)
            assertTrue(matchesName(model.uiState.value, name))
            model.select(target)
            val preview = model.uiState.value
            assertEquals(expected, preview.selectedAccountContent)
            assertFalse(preview.canChangeAccounts)
        }

    @Test
    fun changingDirectoryScopeRechecksAReplacedAccountInTheOpenDetail() =
        withSingleThreadMainModel { fixture, model ->
            val target = fixture.addConnectedAcme()
            model.setOpen(true)
            model.await { it.visibleConnected?.containsKey(target) == true }
            model.select(target)
            val opened = model.await { it.detail.data != null && it.accounts.data != null }
            val old = checkNotNull(opened.accounts.data).single()
            model.openRename(old.id, "Acme")
            assertNotNull(model.renameEditor)

            val replacement = "6addb932-91f8-4192-849e-3dbd7cb87af0"
            fixture.removeAccount(old.id)
            fixture.addCustomAccount(replacement, target.id)
            withLatch({ fixture.accountsReplyGate = it }) {
                // In two panes the service stays selected across directory scope changes.
                model.enterDirectoryTab(ConnectorDirectoryScope.Custom)
                val refreshed = model.await {
                    it.visibleConnected?.get(target)?.accounts?.singleOrNull()?.id == replacement
                }
                assertEquals(replacement, refreshed.selectedAccountContent?.single()?.id)
                assertEquals(replacement, refreshed.directoryAccounts(target)?.single()?.id)
                assertFalse(refreshed.canChangeAccounts)
                assertNull(model.renameEditor)
            }
            val confirmed = model.await { it.canChangeAccounts }
            assertEquals(replacement, confirmed.accounts.data?.single()?.id)
        }

    @Test
    fun reopeningCustomDetailKeepsFreshAccountsUntilTheOverviewConfirmsRemoval() =
        checkCustomAccountRemoval(leaveDetail = false)

    @Test
    fun switchingBackAfterRemovalCannotRestoreThePreviousCustomAccount() =
        checkCustomAccountRemoval(leaveDetail = true)

    private fun checkCustomAccountRemoval(leaveDetail: Boolean) {
        val clock = TestTimeSource()
        withSingleThreadMainModel(clock = clock) { fixture, model ->
            fixture.service.directory.install(savedCalendar())
            val target = fixture.addConnectedAcme()
            model.setOpen(true)
            model.await { it.visibleConnected?.containsKey(target) == true }

            // The directory can age out while open. The detail was read more recently.
            clock += 1.hours
            model.select(target)
            val opened = model.await { it.detail.data != null && it.accounts.data != null }
            val account = checkNotNull(opened.selectedAccountContent).single()
            model.openRename(account.id, "Acme")
            val editor = checkNotNull(model.renameEditor)
            model.pause()
            model.reopen()
            val restored = model.uiState.value
            assertEquals(listOf(account), restored.selectedAccountContent)
            assertEquals(listOf(account), restored.directoryAccounts(target))
            assertFalse(restored.canChangeAccounts)
            assertEquals(editor, model.renameEditor)

            if (leaveDetail) model.select(null)
            fixture.removeAccount(account.id)
            withLatch({ fixture.accountsReplyGate = it }) {
                model.resume()
                val refreshed = model.await { it.connected.confirmedAt != null }
                assertFalse(checkNotNull(refreshed.connected.data).containsKey(target))
                assertNull(model.renameEditor)
                if (!leaveDetail) {
                    assertEquals(
                        emptyList<ConnectorSavedAccount>(),
                        refreshed.selectedAccountContent,
                    )
                }

                // A new built-in still needs branding. It cannot restore the removed account.
                fixture.service.directory.install(initial)
                model.directoryChanged()
                if (leaveDetail) model.select(target)
                assertFalse(model.uiState.value.canChangeAccounts)
                assertEquals(
                    emptyList<ConnectorSavedAccount>(),
                    model.uiState.value.selectedAccountContent,
                )
            }
            model.await { it.canChangeAccounts && it.accounts.data?.isEmpty() == true }
        }
    }

    @Test
    fun reauthorizingOneServiceDoesNotSuggestAddingAnAccountWhileOtherServicesRemain() =
        withSingleThreadMainModel { fixture, model ->
            model.setOpen(true)
            val initial = model.await { it.connected.confirmedAt != null }
            assertEquals(2, initial.directoryAccounts(calendarTarget)?.size)
            withLatch({ fixture.overviewReplyGate = it }) { gate ->
                model.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
                val pending = model.uiState.value
                assertFalse(pending.directoryAccounts(slackTarget).isNullOrEmpty())
                assertNull(pending.directoryAccounts(calendarTarget))
                gate.countDown()
                val live = model.await { it.connected.confirmedAt != null }
                assertEquals(2, live.directoryAccounts(calendarTarget)?.size)
            }
        }

    @Test
    fun emptyBuiltinSnapshotWaitsForCustomMembershipBeforeShowingEmptyOrUnconnected() =
        withSingleThreadMainModel { fixture, model ->
            fixture.clearAccounts()
            val target = fixture.addConnectedAcme()
            fixture.service.directory.install(
                initial.copy(accounts = initial.accounts.copy(upserts = emptyList())),
            )
            withLatch({ fixture.overviewReplyGate = it }) { gate ->
                model.setOpen(true)
                val saved = model.await {
                    it.browse.data != null && it.customConnectors.data != null
                }
                val connected = saved.connectorCatalog(ConnectorDirectoryScope.Connected, null, "")
                assertTrue(connected.pending)
                assertNull(connected.sections)
                val directory = saved.accountDirectory
                val failure = directory.overview.copy(failure = ConnectorReadFailure.Network)
                val failed = saved.copy(accountDirectory = directory.copy(overview = failure))
                assertNull(failed.directoryAccounts(target))
                assertNull(
                    failed.connectorCatalog(ConnectorDirectoryScope.Connected, null, "").sections,
                )
                val all = saved.connectorCatalog(ConnectorDirectoryScope.All, null, "")
                assertFalse(checkNotNull(all.sections).containsTarget(target))
                gate.countDown()
                val live = model.await { it.connected.confirmedAt != null }
                val complete = live.connectorCatalog(ConnectorDirectoryScope.Connected, null, "")
                assertFalse(complete.pending)
                assertEquals(
                    emptyList<ConnectorSavedAccount>(),
                    live.directoryAccounts(calendarTarget),
                )
                assertEquals(1, live.directoryAccounts(target)?.size)
                assertEquals("Acme", complete.sections?.connected?.single()?.name)
            }
        }

    @Test
    fun clearingBuiltinAccountsKeepsCustomRowsWithoutInferringEmptyServices() =
        checkClearingBuiltinAccounts(leaveDetail = false)

    @Test
    fun clearedBuiltinAccountsStayUnknownWhenReopeningTheService() =
        checkClearingBuiltinAccounts(leaveDetail = true)

    private fun checkClearingBuiltinAccounts(leaveDetail: Boolean) =
        withSingleThreadMainModel { fixture, model ->
            fixture.service.directory.install(savedCalendar())
            val target = fixture.addConnectedAcme()
            model.setOpen(true)
            model.await { it.visibleConnected?.containsKey(target) == true }
            model.select(calendarTarget)
            model.await { it.canChangeAccounts }
            model.pause()
            if (leaveDetail) model.select(null)
            fixture.service.directory.install(null)
            model.directoryChanged()
            if (leaveDetail) model.select(calendarTarget)
            val cleared = model.uiState.value
            val catalog = cleared.connectorCatalog(ConnectorDirectoryScope.Connected, null, "")
            assertEquals(target, catalog.sections?.connected?.single()?.target)
            assertTrue(catalog.pending)
            assertNull(cleared.directoryAccounts(slackTarget))
            assertNull(cleared.selectedAccountContent)
            assertFalse(cleared.canChangeAccounts)
        }

    @Test
    fun savedAccountCannotReappearAfterLeavingADeniedService() {
        val clock = TestTimeSource()
        withSingleThreadMainModel(clock = clock) { fixture, model ->
            model.setOpen(true)
            model.await { it.connected.confirmedAt != null }
            fixture.denyAccountReads = true
            model.select(calendarTarget)
            model.await { it.accounts.failure == ConnectorReadFailure.Unavailable }
            model.select(null)
            model.pause()
            fixture.service.directory.install(savedCalendar())
            model.directoryChanged()
            assertNull(model.uiState.value.connected.data?.get(calendarTarget))
            assertNotNull(model.uiState.value.connected.data?.get(slackTarget))
            clock += 1.hours
            model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
            assertNull(model.uiState.value.connected.data?.get(calendarTarget))
            assertNull(model.uiState.value.directoryAccounts(calendarTarget))

            fixture.denyAccountReads = false
            fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            model.resume()
            val verified = model.await { it.connected.confirmedAt != null }
            assertEquals(
                listOf(CONNECTOR_CALENDAR_PRIMARY),
                verified.directoryAccounts(calendarTarget)?.map { it.id },
            )
        }
    }

    @Test
    fun aLaterSyncCannotRestoreSavedAccountsAfterOverviewAccessIsRevoked() {
        val clock = TestTimeSource()
        withSingleThreadMainModel(clock = clock) { fixture, model ->
            fixture.rejectOverviewStatus = 403
            model.setOpen(true)
            model.await { it.connected.failure == ConnectorReadFailure.Unavailable }
            model.pause()
            fixture.service.directory.install(initial)
            model.directoryChanged()
            assertNull(model.uiState.value.connected.data)
            clock += 1.hours
            model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
            assertNull(model.uiState.value.connected.data)
            val catalog =
                model.uiState.value.connectorCatalog(ConnectorDirectoryScope.Connected, null, "")
            assertEquals(ConnectorReadFailure.Unavailable, catalog.failure)
            assertNull(catalog.sections)

            fixture.rejectOverviewStatus = null
            model.resume()
            val verified = model.await { it.connected.data != null }
            assertEquals(2, verified.directoryAccounts(calendarTarget)?.size)
        }
    }

    @Test
    fun openingPermissionsKeepsAccountsVerifiedAfterAnOverviewDenial() =
        withSingleThreadMainModel { fixture, model ->
            // The saved checkpoint predates Calendar. A fresh service read confirms both accounts.
            fixture.service.directory.install(initial)
            fixture.rejectOverviewStatus = 403
            model.setOpen(true)
            model.await { it.connected.failure == ConnectorReadFailure.Unavailable }

            fixture.setFirewallGrant(CONNECTOR_CALENDAR, OTHER_CONNECTOR_ENDPOINTS, "deny")
            model.select(calendarTarget)
            val verified = model.await { it.detail.data != null && it.accounts.data?.size == 2 }
            model.showPermissions()
            val permissions = model.await {
                it.permissionGrants.data != null || it.selectedAccountContent.isNullOrEmpty()
            }
            assertEquals(verified.accounts.data, permissions.selectedAccountContent)
            assertEquals(
                ConnectorFirewallPolicy.Deny,
                permissions.permissionGrants.data?.get(OTHER_CONNECTOR_ENDPOINTS)?.policy,
            )
            assertTrue(permissions.canEditPermissions)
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
        assertFalse(directory.policies("gitlab").getValue("second").enabled)
        assertEquals(
            ConnectorFirewallPolicy.Deny,
            directory.grants("gitlab").getValue("read").policy,
        )
        val next = checkNotNull(directory.refresh("user", "org") { true })
        assertEquals(listOf("second"), next.accounts.upserts.map { it.id })
        assertTrue(directory.grants("gitlab").isEmpty())
        assertTrue(next.accounts.reset && next.accounts.deletes.isEmpty())
    }

    @Test
    fun savedAccountUsesCurrentScopeChecksAndDoesNotRefetchPersonalLists() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val row =
                initial.accounts.upserts
                    .first()
                    .copy(
                        id = CONNECTOR_CALENDAR_SECONDARY,
                        connectorSlug = CONNECTOR_CALENDAR,
                        displayName = "Local calendar",
                    )
            service.directory.beginRead()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { service.connected() }
            assertFalse(opening.isCompleted)
            service.directory.install(
                initial.copy(accounts = initial.accounts.copy(upserts = listOf(row))),
            )
            val target = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val overview = opening.await()
            assertEquals(setOf(target), overview.keys)
            assertEquals("Local calendar", overview.getValue(target).accounts.single().displayName)
            val checked = service.accounts(target).single()
            assertEquals(row.id, checked.id)
            assertTrue(checked.scopeMismatch)
            assertFalse(checkNotNull(checked.policy).enabled)
            assertEquals(
                listOf("/api/connector-account-access" to CONNECTOR_CALENDAR),
                fixture.chatConnectorReads.toList(),
            )
        }
    }

    @Test
    fun aWriteWaitsForItsDeltaAndAnEmptyDirectoryDoesNotRequestLegacyPolicies() = runBlocking {
        val directory = ConnectorDirectory { _, _ ->
            initial.copy(
                accounts =
                    ConnectorSyncPageAccounts(3, false, listOf("first", "second"), emptyList()),
                permissions = ConnectorSyncPagePermissions(1, false, emptyList(), emptyList()),
            )
        }
        directory.install(initial)
        directory.invalidate()
        val loading = async(start = CoroutineStart.UNDISPATCHED) { directory.policies("gitlab") }
        assertFalse(loading.isCompleted)
        directory.refresh("user", "org") { true }
        assertEquals(emptyMap<String, ConnectorMemberPolicy>(), loading.await())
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
