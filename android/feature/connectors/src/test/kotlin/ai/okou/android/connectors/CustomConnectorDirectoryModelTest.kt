package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.connectors.CustomConnectorAccessMode as AccessMode
import ai.okou.android.connectors.CustomConnectorAuthMode as AuthMode
import ai.okou.android.connectors.CustomConnectorSaveProblem as SaveProblem
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlin.time.*
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

private const val CUSTOM_HTTP_ID = "44444444-4444-4444-8444-444444444441"
private const val CUSTOM_MCP_ID = "44444444-4444-4444-8444-444444444442"
private const val CUSTOM_HTTP_ACCOUNT = "55555555-5555-4555-8555-555555555551"

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class CustomConnectorModelTestFixture : ConnectorModelTestFixture() {
    protected fun withCustomModel(
        vararg connectors: FixtureCustomConnector,
        configure: (ConnectorApiFixture) -> Unit = {},
        loadBrowse: Boolean = true,
        clock: TimeSource = TimeSource.Monotonic,
        realtimeInvalidations: Flow<ConnectorRealtimeInvalidation> = emptyFlow(),
        onAccountChanged: ((ConnectorTarget, String?) -> Unit)? = null,
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withSingleThreadMainModel(
            configure = { fixture ->
                connectors.forEach(fixture::addCustomConnector)
                configure(fixture)
            },
            clock = clock,
            realtimeInvalidations = realtimeInvalidations,
            onAccountChanged = onAccountChanged,
        ) { fixture, model ->
            model.setOpen(true, loadBrowse = loadBrowse, loadCustom = true)
            model.await { it.connected.data != null && it.customConnectors.data != null }
            exercise(fixture, model)
        }

    protected suspend fun ConnectorApiFixture.whileAwaitingCredentials(
        submit: () -> Boolean,
        refresh: suspend () -> Unit,
    ) {
        val token = SuspendGate()
        onToken = token::hold
        completeOnExit(token.release) {
            assertTrue(submit())
            withTimeout(10.seconds) { token.started.await() }
            onToken = null
            refresh()
        }
    }

    protected fun ConnectorApiFixture.addHttpAccount(
        name: String = "Prod Billing",
        email: String = "custom@example.com",
        authMethod: String = "manual",
    ) = addCustomAccount(CUSTOM_HTTP_ACCOUNT, CUSTOM_HTTP_ID, name, email, authMethod = authMethod)

    protected fun ConnectorModel.openCreateSession(): CustomConnectorEditorSession {
        assertTrue(openCustomCreate())
        return checkNotNull(uiState.value.customEditor?.session)
    }

    protected fun ConnectorModel.openEditSession(id: String): CustomConnectorEditorSession {
        assertTrue(openCustomEdit(id))
        return checkNotNull(uiState.value.customEditor?.session)
    }

    protected fun ConnectorModel.openOAuthSession(secret: String): CustomConnectorEditorSession =
        openCreateSession().apply {
            selectAuthMode(AuthMode.OAuth)
            oauthClientSecret.setTextAndPlaceCursorAtEnd(secret)
        }

    protected suspend fun ConnectorModel.saveAndAwaitCreation(): ConnectorUiState {
        assertTrue(requestCustomEditorSave())
        return await { it.customEditor == null && it.createdCustomConnector != null }
    }

    // Either reply can update both views and the editor. Finish both reads before changing the
    // server again so the slower one cannot observe the next step's permissions or removal.
    protected suspend fun ConnectorModel.awaitCustomRefresh(
        predicate: (ConnectorUiState) -> Boolean,
    ) = await {
        it.customConnectors.startedAt == null && it.detail.startedAt == null && predicate(it)
    }

    protected suspend fun ConnectorModel.awaitOwner(
        target: ConnectorTarget.Custom,
        owner: Boolean,
        extra: (ConnectorUiState) -> Boolean = { true },
    ) = awaitCustomRefresh {
        it.detail.data?.customDefinition?.access?.owner == owner &&
            it.userCustomByTarget?.get(target)?.access?.owner == owner &&
            extra(it)
    }

    protected suspend fun verify403RefreshesOwnership(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        target: ConnectorTarget.Custom,
        action: () -> Boolean,
    ) {
        fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessOwner = false) }
        assertTrue(action())
        val forbidden = model.awaitProblem(ConnectorProblem.Failed)
        assertEquals(ConnectorProblem.Failed, forbidden.action?.problem)
        val refreshed = model.awaitOwner(target, owner = false)
        assertTrue(refreshed.userCustomByTarget?.containsKey(target) == true)
        model.dismissAction()
    }

    protected suspend fun setAccessAndAwaitCanEdit(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        target: ConnectorTarget.Custom,
        accessMode: String,
        canEdit: Boolean,
        extra: (ConnectorUiState) -> Boolean = { true },
    ) {
        fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessMode = accessMode) }
        model.invalidateTarget(target)
        model.awaitCustomRefresh {
            it.customEditor?.session?.baseline?.canEdit == canEdit && extra(it)
        }
    }

    protected fun httpConnector(
        prefixTemplates: List<String> = listOf("https://billing.internal/v1"),
        authMode: String = "manual",
        accessMode: String = "private",
        accessOwner: Boolean = true,
        headerInjections: List<FixtureCustomInjection> = emptyList(),
    ) =
        FixtureCustomConnector(
            id = CUSTOM_HTTP_ID,
            slug = "_billing",
            displayName = "Billing API",
            prefixTemplates = prefixTemplates,
            authMode = authMode,
            accessMode = accessMode,
            accessOwner = accessOwner,
            headerInjections = headerInjections,
        )

    protected fun oauthHttpConnector(
        slug: String = "_oauth_shared",
        displayName: String = "Shared OAuth",
        prefix: String = "https://shared.example.com/v1",
        clientId: String = "client-shared",
        iconDataUrl: String? = null,
    ) =
        FixtureCustomConnector(
            id = CUSTOM_HTTP_ID,
            slug = slug,
            displayName = displayName,
            prefixTemplates = listOf(prefix),
            authMode = "oauth",
            providerAdapter = "standard",
            iconDataUrl = iconDataUrl,
            accessMode = "editor",
            accessOwner = false,
            oauthConfig =
                FixtureCustomOAuthConfig(
                    clientId = clientId,
                    authorizationUrl = "https://auth.example.com/authorize",
                    tokenUrl = "https://auth.example.com/token",
                ),
        )

    protected suspend fun ConnectorModel.selectCustom(
        id: String,
        requireAccounts: Boolean = false,
        requireDirectory: Boolean = false,
        requireConnected: Boolean = false,
        extra: (ConnectorUiState) -> Boolean = { true },
    ): Pair<ConnectorTarget.Custom, ConnectorUiState> {
        val target = ConnectorTarget.Custom(id)
        select(target)
        val state = await {
            it.target == target &&
                it.detail.data?.customDefinition != null &&
                (!requireAccounts || it.accounts.data != null) &&
                (!requireDirectory || it.userCustomByTarget?.containsKey(target) == true) &&
                (!requireConnected || it.visibleConnected?.containsKey(target) == true) &&
                extra(it)
        }
        return target to state
    }
}

internal class CustomConnectorDirectoryModelTest : CustomConnectorModelTestFixture() {
    @Test
    fun mixedResultsKeepLocalAndServerMatchesInTheirOwnGroups() {
        fun service(id: Int, slug: String, name: String) =
            FixtureCustomConnector(
                "52000000-0000-4000-8000-00000000000$id",
                slug,
                name,
                prefixTemplates = listOf("https://google.example.com"),
            )

        withCustomModel(
            httpConnector(),
            service(1, "_outbox", "Outbox"),
            service(2, "_work", "ledger"),
            service(3, "_home", "Ledger"),
            FixtureCustomConnector(
                "52000000-0000-4000-8000-000000000004",
                "_feishu",
                "Google Sync",
                authMode = "oauth",
                providerAdapter = "feishu",
            ),
            configure = { it.addHttpAccount(name = "Google reports") },
        ) { _, model ->
            val ready = model.await { it.browse.data != null && it.connected.confirmedAt != null }
            val all =
                checkNotNull(ready.connectorCatalog(ConnectorDirectoryScope.All, null, "").sections)
            assertEquals(
                listOf("_billing", CONNECTOR_CALENDAR, "slack"),
                all.connected.map { it.slug },
            )
            val unconnected = listOf("_work", "_home", "_outbox")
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
            assertEquals(listOf("_billing", CONNECTOR_CALENDAR), results.connected.map { it.slug })
            assertTrue(results.custom.isEmpty())
            assertEquals(unconnected + "google-drive", results.discover.map { it.slug })
            val custom =
                checkNotNull(
                    matched.connectorCatalog(ConnectorDirectoryScope.Custom, null, query).sections,
                )
            assertEquals(listOf("_billing") + unconnected, custom.discover.map { it.slug })
        }
    }

    @Test
    fun customScopeTabEntryWithholdsExpiredCustomSnapshotWhileKeepingBrowse() {
        val clock = TestTimeSource()
        withCustomModel(httpConnector(), clock = clock) { _, model ->
            val initial = model.await {
                it.browse.data != null &&
                    it.connected.data != null &&
                    it.customConnectors.data != null
            }
            model.pause()
            clock += 10.minutes
            model.enterDirectoryTab(ConnectorDirectoryScope.Custom)
            assertNull(model.uiState.value.customConnectors.data)
            assertNull(model.uiState.value.connected.data)
            assertEquals(initial.browse, model.uiState.value.browse)

            model.resume()
            val reloaded = model.await {
                it.customConnectors.data?.any { connector -> connector.id == CUSTOM_HTTP_ID } ==
                    true && it.connected.data != null
            }
            assertNotNull(reloaded.customConnectors.data)
        }
    }

    @Test
    fun ownerShareUpdatesAccessMetadataAndRejectsNoOpOrNonOwner() =
        withCustomModel(
            httpConnector(),
            docsMcpConnector(CUSTOM_MCP_ID)
                .copy(
                    endpoint = "https://mcp.example/sse",
                    accessMode = "editor",
                    accessOwner = false,
                ),
        ) { fixture, model ->
            val (ownerTarget, _) = model.selectCustom(CUSTOM_HTTP_ID, requireDirectory = true)

            assertFalse(
                model.shareCustomConnector(CUSTOM_HTTP_ID, AccessMode.Private, AccessMode.Private),
            )
            assertFalse(
                model.shareCustomConnector(CUSTOM_HTTP_ID, AccessMode.Editor, AccessMode.Viewer),
            )
            assertTrue(fixture.customShareWrites.isEmpty())

            assertTrue(
                model.shareCustomConnector(CUSTOM_HTTP_ID, AccessMode.Private, AccessMode.Viewer),
            )
            val shared = model.await { it.action?.result == ConnectorResult.CustomShared }
            assertEquals(listOf(CUSTOM_HTTP_ID to "viewer"), fixture.customShareWrites.toList())
            assertEquals(AccessMode.Viewer, shared.detail.data?.customDefinition?.access?.mode)
            val actualMode = shared.userCustomByTarget?.get(ownerTarget)?.access?.mode
            assertEquals(AccessMode.Viewer, actualMode)
            model.dismissAction()

            // Switch to non-owner editor target: sharing is rejected locally.
            model.selectCustom(CUSTOM_MCP_ID)
            assertFalse(
                model.shareCustomConnector(CUSTOM_MCP_ID, AccessMode.Editor, AccessMode.Private),
            )
            assertEquals(1, fixture.customShareWrites.size)
        }

    @Test
    fun shareHandles403OwnershipRefreshAnd404ConnectorEviction() =
        withCustomModel(httpConnector(accessMode = "viewer")) { fixture, model ->
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID, requireDirectory = true)

            // 403 refreshes stale ownership without removing connector locally.
            verify403RefreshesOwnership(fixture, model, target) {
                model.shareCustomConnector(CUSTOM_HTTP_ID, AccessMode.Viewer, AccessMode.Editor)
            }

            // Restore ownership locally, then delete remotely to exercise 404 eviction.
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessOwner = true) }
            model.invalidateTarget(target)
            model.awaitOwner(target, owner = true)

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            assertTrue(
                model.shareCustomConnector(CUSTOM_HTTP_ID, AccessMode.Viewer, AccessMode.Private),
            )
            val missing = model.awaitProblem(ConnectorProblem.ConnectorUnavailable)
            assertEquals(ConnectorReadFailure.Unavailable, missing.detail.failure)
            assertFalse(target in checkNotNull(missing.userCustomByTarget))
        }

    @Test
    fun lateDirectoryOrDetailCannotRollBackTheOAuthRouteUsedByARename() {
        val route = "https://shared.example.com/v3"
        withOutOfOrderReads({ it.copy(prefixTemplates = listOf(route)) }) { fixture, model ->
            // The existing draft still contains v1. Saving it needs a new disconnect review.
            assertTrue(model.requestCustomEditorSave())
            assertTrue(model.uiState.value.customEditor!!.oauthConfirmPending)
            assertTrue(fixture.customUpdateWrites.isEmpty())
            model.closeCustomEditor()

            val session = model.openEditSession(CUSTOM_HTTP_ID)
            assertEquals(route, session.prefixesRaw.text.toString())
            session.displayName.setTextAndPlaceCursorAtEnd("Billing")
            assertTrue(model.requestCustomEditorSave())
            model.await { it.customEditor == null }
            val write = fixture.customUpdateWrites.single().second
            assertEquals(route, write["prefixTemplates"]!!.jsonArray.single().jsonPrimitive.content)
        }
    }

    @Test
    fun lateDirectoryOrDetailCannotRestoreEditorAccess() {
        withOutOfOrderReads({ it.copy(accessMode = "viewer") }) { fixture, model ->
            assertFalse(model.requestCustomEditorSave())
            model.closeCustomEditor()
            assertFalse(model.openCustomEdit(CUSTOM_HTTP_ID))
            assertTrue(fixture.customUpdateWrites.isEmpty())
        }
    }

    private fun withOutOfOrderReads(
        change: (FixtureCustomConnector) -> FixtureCustomConnector,
        verify: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        for (lateDirectory in listOf(false, true)) {
            withCustomModel(oauthHttpConnector()) { fixture, model ->
                val (target, initial) = model.selectCustom(CUSTOM_HTTP_ID)
                val original = checkNotNull(initial.detail.data?.customDefinition)
                model.select(null)
                val reply = LatchGate()
                fun readDirectory() = model.enterDirectoryTab(ConnectorDirectoryScope.Custom)
                releaseLatches(reply.release) {
                    if (lateDirectory) {
                        fixture.onCustomDirectoryReply = { reply.hold(10) }
                        readDirectory()
                    } else {
                        fixture.onCustomDetailReply = { reply.hold(10) }
                        model.select(target)
                    }
                    reply.started.awaitReady()
                    fixture.onCustomDirectoryReply = null
                    fixture.onCustomDetailReply = null
                    fixture.updateCustomConnector(target.id, change)
                    if (lateDirectory) model.select(target)
                    val draft = model.openEditSession(target.id)
                    draft.displayName.setTextAndPlaceCursorAtEnd("Unpublished")
                    if (!lateDirectory) readDirectory()
                    model.await {
                        val latest =
                            if (lateDirectory) it.detail.data?.customDefinition
                            else it.userCustomByTarget?.get(target)
                        latest != null && latest.updatedAt > original.updatedAt
                    }
                }
                val settled = model.await {
                    it.detail.startedAt == null && it.customConnectors.startedAt == null
                }
                val latest = checkNotNull(settled.detail.data?.customDefinition)
                assertTrue(latest.updatedAt > original.updatedAt)
                assertEquals(latest, settled.userCustomByTarget?.get(target))
                assertEquals(latest, settled.customEditor?.session?.baseline)
                verify(fixture, model)
            }
        }
    }

    @Test
    fun deleteRequiresTheReviewedConnectorNameAndCurrentOwnership() =
        withCustomModel(httpConnector(accessMode = "editor")) { fixture, model ->
            val (target, initial) = model.selectCustom(CUSTOM_HTTP_ID, requireDirectory = true)
            val reviewed = checkNotNull(initial.deleteTarget)

            fixture.updateCustomConnector(reviewed.id) { it.copy(displayName = "Payroll API") }
            model.invalidateTarget(target)
            val renamed =
                model.awaitOwner(target, owner = true) {
                    it.detail.data?.customDefinition?.displayName == "Payroll API"
                }
            assertFalse(model.deleteCustomConnector(reviewed))
            val beforeRevocation = checkNotNull(renamed.deleteTarget)

            fixture.updateCustomConnector(reviewed.id) { it.copy(accessOwner = false) }
            model.invalidateTarget(target)
            model.awaitOwner(target, owner = false)
            assertFalse(model.deleteCustomConnector(beforeRevocation))
            assertTrue(fixture.customDeleteRequests.isEmpty())

            fixture.updateCustomConnector(reviewed.id) { it.copy(accessOwner = true) }
            model.invalidateTarget(target)
            val restored = model.awaitOwner(target, owner = true)
            assertFalse(model.deleteCustomConnector(beforeRevocation))
            assertTrue(model.deleteCustomConnector(checkNotNull(restored.deleteTarget)))
            model.await { it.action?.result == ConnectorResult.CustomDeleted }
            assertEquals(listOf(reviewed.id), fixture.customDeleteRequests)
        }

    @Test
    fun restoringTheConnectorNameDuringTokenLookupCannotReviveTheDelete() =
        withCustomModel(
            httpConnector(),
            configure = ConnectorApiFixture::clearAccounts,
            loadBrowse = false,
        ) { fixture, model ->
            val (target, initial) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            val reviewed = checkNotNull(initial.deleteTarget)
            suspend fun rename(name: String) {
                fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(displayName = name) }
                model.invalidateTarget(target)
                model.awaitOwner(target, owner = true) {
                    it.detail.data?.customDefinition?.displayName == name
                }
            }
            fixture.whileAwaitingCredentials({ model.deleteCustomConnector(reviewed) }) {
                rename("Payroll API")
                rename(reviewed.displayName)
            }
            val restored = model.await { it.action?.busy != true }
            assertTrue(fixture.customDeleteRequests.isEmpty())
            assertFalse(model.deleteCustomConnector(reviewed))
            assertTrue(model.deleteCustomConnector(checkNotNull(restored.deleteTarget)))
            model.await { it.action?.result == ConnectorResult.CustomDeleted }
            assertEquals(listOf(CUSTOM_HTTP_ID), fixture.customDeleteRequests)
        }

    @Test
    fun deleteHandles403ByPreservingAnd404ByConvergingToDeleted() =
        withCustomModel(httpConnector(accessMode = "viewer")) { fixture, model ->
            val (target, initial) = model.selectCustom(CUSTOM_HTTP_ID, requireDirectory = true)

            // 403 keeps local definition intact and refreshes ownership.
            verify403RefreshesOwnership(fixture, model, target) {
                model.deleteCustomConnector(checkNotNull(initial.deleteTarget))
            }

            // Uncertain 503 after server deletion also reconciles connected overview.
            fixture.addHttpAccount()
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessOwner = true) }
            model.invalidateTarget(target, accountAccessChanged = true)
            val connected =
                model.awaitOwner(target, owner = true) {
                    it.visibleConnected?.containsKey(target) == true &&
                        it.accounts.data?.singleOrNull()?.id == CUSTOM_HTTP_ACCOUNT
                }

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            fixture.customDeleteStatus = 503
            assertTrue(model.deleteCustomConnector(checkNotNull(connected.deleteTarget)))
            model.awaitProblem(ConnectorProblem.Failed)
            model.awaitCustomRefresh {
                it.detail.failure == ConnectorReadFailure.Unavailable &&
                    it.userCustomByTarget?.containsKey(target) == false &&
                    it.visibleConnected?.containsKey(target) == false
            }
            model.dismissAction()

            // Re-seed and delete remotely so DELETE gets 404 and converges cleanly.
            fixture.customDeleteStatus = null
            fixture.addCustomConnector(httpConnector(accessMode = "viewer"))
            model.invalidateTarget(target)
            val restored = model.awaitOwner(target, owner = true)

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            assertTrue(model.deleteCustomConnector(checkNotNull(restored.deleteTarget)))
            val deleted = model.await { it.action?.result == ConnectorResult.CustomDeleted }
            assertFalse(target in checkNotNull(deleted.userCustomByTarget))
            assertEquals(3, fixture.customDeleteRequests.size)
        }
}

internal class CustomConnectorReceiptTest : CustomConnectorModelTestFixture() {
    private val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)

    private suspend fun <T> ConnectorModel.withHeldReceipt(
        fixture: ConnectorApiFixture,
        exercise: suspend (String) -> T,
    ): T {
        val reply = LatchGate()
        fixture.onAccountListReply = reply::hold
        return releaseLatchesResult(reply.release) {
            openCustomAuthorization(connectionId = null)
            customAuthorization.submitValues(emptyMap())
            reply.started.awaitReady()
            fixture.onAccountListReply = null
            exercise(checkNotNull(customAuthorization.state.value?.authorizedConnectionId))
        }
    }

    @Test
    fun accessChangeDuringReadbackKeepsOnlyTheNewAccount() =
        verifyRemovalDuringReadback(
            ConnectorRealtimeInvalidation(accountAccessChanged = true),
            removeExisting = true,
        )

    @Test
    fun targetedRemovalDuringReadbackKeepsTheNewAccountOutOfNaming() =
        verifyRemovalDuringReadback(ConnectorRealtimeInvalidation(targets = setOf(target)))

    @Test
    fun resyncDuringReadbackKeepsTheRemovedAccountOutOfDetail() =
        verifyRemovalDuringReadback(ConnectorRealtimeInvalidation(resync = true))

    private fun verifyRemovalDuringReadback(
        change: ConnectorRealtimeInvalidation,
        removeExisting: Boolean = false,
    ) {
        val realtime = MutableSharedFlow<ConnectorRealtimeInvalidation>()
        withCustomModel(
            httpConnector(authMode = "none"),
            configure = { if (removeExisting) it.addHttpAccount() },
            realtimeInvalidations = realtime,
        ) { fixture, model ->
            fixture.defaultCustomAccountDisplayName = false
            val (_, initial) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            val (added, removed) =
                model.withHeldReceipt(fixture) { receipt ->
                    val removed = if (removeExisting) CUSTOM_HTTP_ACCOUNT else receipt
                    fixture.removeAccount(removed)
                    realtime.emit(change)

                    // The initial list is already empty when removing the new account.
                    val refreshed = model.await {
                        it.accounts.confirmedAt != initial.accounts.confirmedAt &&
                            it.accounts.data != null
                    }
                    assertNull(refreshed.currentAccount(removed))
                    receipt to removed
                }

            val settled = model.await {
                it.action?.result == ConnectorResult.Authorized &&
                    it.connected.confirmedAt != initial.connected.confirmedAt &&
                    it.connected.startedAt == null
            }
            val expected = if (added == removed) null else listOf(added)
            assertEquals(expected.orEmpty(), settled.selectedAccountContent?.map { it.id })
            val connected = checkNotNull(settled.visibleConnected)[target]
            assertEquals(expected, connected?.accounts?.map { it.id })
            assertEquals(added, settled.action?.target?.connectionId)
            assertEquals(1, fixture.customValuesWrites.size)
            model.dismissAction()
            model.openRename(removed, "Removed")
            assertNull(model.renameEditor)
            assertEquals(added != removed, model.openPostConnectNaming(added))
        }
    }

    @Test
    fun resumingWithDeniedPoliciesSharesThePendingReceiptRead() =
        withCustomModel(httpConnector(authMode = "none")) { fixture, model ->
            model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            fixture.denyPolicyReads = true
            val added =
                model.withHeldReceipt(fixture) { receipt ->
                    // A competing policy denial would restart the receipt and its account list.
                    withLatch({ fixture.policyReadReplyGate = it }) {
                        model.pauseAndResume()
                        val resumed = model.await {
                            it.visibleConnected?.get(target)?.accounts?.singleOrNull()?.id ==
                                receipt
                        }
                        assertNull(resumed.accounts.startedAt)
                    }
                    receipt
                }
            val settled = model.awaitAuthorized()
            assertEquals(added, settled.accounts.data?.single()?.id)
            assertEquals(1, fixture.customValuesWrites.size)
        }
}

internal class CustomConnectorEditorModelTest : CustomConnectorModelTestFixture() {
    // The token hook is shared. Keep discovery and account inspections from taking the save's gate.
    private fun withIsolatedEditorModel(
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withCustomModel(
            oauthHttpConnector(),
            configure = ConnectorApiFixture::clearAccounts,
            loadBrowse = false,
            exercise = exercise,
        )

    @Test
    fun updateCustomConnectorHandlesIconOptionalityEditorPermissionsAndOAuthDisconnectConfirmation() =
        withCustomModel(
            oauthHttpConnector(
                "_oauth_billing",
                displayName = "OAuth Billing",
                prefix = "https://billing.example.com/v1",
                clientId = "client-1",
                iconDataUrl = VALID_CUSTOM_CONNECTOR_PNG_DATA_URL,
            ),
            docsMcpConnector(CUSTOM_MCP_ID)
                .copy(
                    slug = "_viewer_mcp",
                    displayName = "Viewer MCP",
                    endpoint = "https://viewer.example.com/mcp",
                    accessMode = "viewer",
                    accessOwner = false,
                ),
            configure = { it.addHttpAccount("Prod OAuth", authMethod = "oauth") },
        ) { fixture, model ->
            // Non-owner viewer cannot open edit.
            model.selectCustom(CUSTOM_MCP_ID)
            assertFalse(model.openCustomEdit(CUSTOM_MCP_ID))

            // Non-owner editor CAN open edit.
            model.selectCustom(CUSTOM_HTTP_ID, extra = { it.accounts.data?.size == 1 })
            val session = model.openEditSession(CUSTOM_HTTP_ID)

            // Non-breaking rename omits iconDataUrl and clientSecret, and does not ask for OAuth
            // confirmation.
            session.displayName.setTextAndPlaceCursorAtEnd("OAuth Billing v2")
            assertTrue(model.requestCustomEditorSave())
            model.await { it.customEditor == null }
            val renameWrite = fixture.customUpdateWrites.last().second
            assertFalse("iconDataUrl" in renameWrite)
            assertFalse("storageVersion" in renameWrite)
            assertFalse("skillMarkdown" in renameWrite)
            assertFalse("clientSecret" in renameWrite["oauthConfig"]!!.jsonObject)
            assertEquals("OAuth Billing v2", model.uiState.value.detail.data?.entry?.name)

            // Removing icon sends explicit null, while rotating OAuth scopes triggers confirmation
            // and disconnects accounts.
            val breakingSession = model.openEditSession(CUSTOM_HTTP_ID)
            model.removeCustomEditorIcon()
            val prefix = "https://billing.example.com/v1"
            breakingSession.prefixesRaw.setTextAndPlaceCursorAtEnd(" $prefix \n\n")
            breakingSession.oauthScopesRaw.setTextAndPlaceCursorAtEnd(" write\tread write\n")
            assertTrue(model.requestCustomEditorSave())
            val pendingConfirm = model.await { it.customEditor?.oauthConfirmPending == true }
            assertFalse(pendingConfirm.customEditor!!.saving)

            model.dismissCustomEditorOAuthConfirm()
            assertFalse(model.uiState.value.customEditor!!.oauthConfirmPending)

            assertTrue(model.requestCustomEditorSave())
            model.await { it.customEditor?.oauthConfirmPending == true }
            assertTrue(model.confirmCustomEditorOAuthSave())
            val updated = model.await {
                it.customEditor == null && it.accounts.data?.isEmpty() == true
            }
            assertNull(updated.detail.data?.customDefinition?.iconDataUrl)
            val write = fixture.customUpdateWrites.last().second
            assertEquals(JsonNull, write["iconDataUrl"])
            assertEquals(
                prefix,
                write.getValue("prefixTemplates").jsonArray.single().jsonPrimitive.content,
            )
            val oauth = write.getValue("oauthConfig").jsonObject
            assertEquals(
                listOf("write", "read"),
                oauth.getValue("scopes").jsonArray.map { it.jsonPrimitive.content },
            )
        }

    @Test
    fun updateCustomConnectorReconciles403And404Failures() =
        withCustomModel(
            httpConnector(
                listOf("https://billing.example.com/v1"),
                authMode = "none",
                accessMode = "editor",
                accessOwner = false,
            ),
        ) { fixture, model ->
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID)

            val session = model.openEditSession(CUSTOM_HTTP_ID)
            session.displayName.setTextAndPlaceCursorAtEnd("Billing Edited")

            // Keep the 403 visible when the follow-up read still shows editor access.
            val before = model.uiState.value
            fixture.customUpdateStatus = 403
            assertTrue(model.requestCustomEditorSave())
            val capabilityForbidden = model.awaitCustomRefresh {
                it.customEditor?.saving == false &&
                    it.customConnectors.confirmedAt != before.customConnectors.confirmedAt &&
                    it.detail.confirmedAt != before.detail.confirmedAt
            }
            assertEquals(SaveProblem.Forbidden, capabilityForbidden.customEditor?.problem)
            assertEquals(true, capabilityForbidden.customEditor?.session?.baseline?.canEdit)
            fixture.customUpdateStatus = null

            // Revoke edit access on server -> 403 surfaces Forbidden and refreshes baseline
            // canEdit=false.
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessMode = "viewer") }
            assertTrue(model.requestCustomEditorSave())
            val forbidden = model.awaitCustomRefresh {
                it.customEditor?.saving == false &&
                    it.customEditor.problem == SaveProblem.Forbidden &&
                    it.customEditor.session.baseline?.canEdit == false
            }
            val actual = forbidden.customEditor?.session?.displayName?.text.toString()
            assertEquals("Billing Edited", actual)
            assertTrue(forbidden.customEditor!!.statusIsError)

            // Restore edit permission, then delete remotely -> 404 surfaces Unavailable and evicts
            // from catalog.
            setAccessAndAwaitCanEdit(fixture, model, target, "editor", canEdit = true) {
                it.customEditor?.problem == null
            }

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            assertTrue(model.requestCustomEditorSave())
            val missing = model.await {
                it.customEditor?.saving == false &&
                    it.customEditor.problem == SaveProblem.Unavailable &&
                    it.userCustomByTarget?.containsKey(target) == false
            }
            assertEquals(ConnectorReadFailure.Unavailable, missing.detail.failure)
            assertFalse(model.requestCustomEditorSave())
            assertEquals(3, fixture.customUpdateWrites.size)
        }

    @Test
    fun directoryRouteChangeBeforeRenameDispatchRequiresOAuthReview() =
        withIsolatedEditorModel { fixture, model ->
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            val session = model.openEditSession(CUSTOM_HTTP_ID)
            session.displayName.setTextAndPlaceCursorAtEnd("Billing")
            val routes = listOf("https://shared.example.com/v3")

            fixture.whileAwaitingCredentials(model::requestCustomEditorSave) {
                fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(prefixTemplates = routes) }
                model.enterDirectoryTab(ConnectorDirectoryScope.Custom)
                val refreshed = model.await {
                    it.userCustomByTarget?.get(target)?.prefixTemplates == routes
                }
                assertFalse(refreshed.customEditor!!.saving)
                assertEquals("Billing", session.displayName.text.toString())
            }
            assertTrue(model.requestCustomEditorSave())
            assertTrue(model.uiState.value.customEditor!!.oauthConfirmPending)
            assertTrue(fixture.customUpdateWrites.isEmpty())
        }

    @Test
    fun directoryRemovalRetiresOAuthConfirmationAndCancelsUnsentUpdates() =
        withIsolatedEditorModel { fixture, model ->
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            val session = model.openEditSession(CUSTOM_HTTP_ID)
            val edited = "https://shared.example.com/v2"
            session.prefixesRaw.setTextAndPlaceCursorAtEnd(edited)

            suspend fun loseAccess() {
                fixture.removeCustomConnector(CUSTOM_HTTP_ID)
                model.enterDirectoryTab(ConnectorDirectoryScope.Custom)
                val removed = model.await { it.userCustomByTarget?.containsKey(target) == false }
                val editor = checkNotNull(removed.customEditor)
                assertFalse(editor.oauthConfirmPending)
                assertFalse(editor.saving)
                assertEquals(SaveProblem.Unavailable, editor.problem)
                assertEquals(edited, session.prefixesRaw.text.toString())
                assertFalse(model.confirmCustomEditorOAuthSave())
                assertFalse(model.requestCustomEditorSave())
            }

            assertTrue(model.requestCustomEditorSave())
            loseAccess()

            fixture.addCustomConnector(oauthHttpConnector())
            model.invalidateTarget(target)
            model.await {
                it.detail.data != null &&
                    it.userCustomByTarget?.containsKey(target) == true &&
                    it.accounts.startedAt == null &&
                    it.connected.startedAt == null
            }
            assertTrue(model.requestCustomEditorSave())
            fixture.whileAwaitingCredentials(model::confirmCustomEditorOAuthSave) { loseAccess() }
            assertTrue(fixture.customUpdateWrites.isEmpty())
            model.closeCustomEditor()
            assertFalse(model.openCustomEdit(CUSTOM_HTTP_ID))
        }

    @Test
    fun directoryRemovalRetiresTheCachedDetailBeforeReentry() =
        withCustomModel(oauthHttpConnector()) { fixture, model ->
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID)
            model.select(null)
            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            model.enterDirectoryTab(ConnectorDirectoryScope.Custom)
            model.await { it.userCustomByTarget?.containsKey(target) == false }

            model.select(target)
            assertFalse(model.openCustomEdit(CUSTOM_HTTP_ID))
        }

    @Test
    fun unavailableDetailBlocksActionsEvenWhenTheDirectoryStillListsTheOwner() =
        withCustomModel(httpConnector(accessMode = "viewer")) { fixture, model ->
            model.setOpen(true, loadBrowse = false)
            val (target, initial) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            model.invalidateTarget(target)
            val denied = model.await { it.detail.failure == ConnectorReadFailure.Unavailable }
            assertTrue(denied.userCustomByTarget?.get(target)?.access?.owner == true)
            assertFalse(model.openCustomEdit(CUSTOM_HTTP_ID))
            assertFalse(
                model.shareCustomConnector(CUSTOM_HTTP_ID, AccessMode.Viewer, AccessMode.Private),
            )
            assertFalse(model.deleteCustomConnector(checkNotNull(initial.deleteTarget)))
        }

    @Test
    fun detailRouteChangeBeforeConfirmedOAuthDispatchKeepsDraftForRetry() =
        withIsolatedEditorModel { fixture, model ->
            model.setOpen(true, loadBrowse = false, loadCustom = false)
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            val session = model.openEditSession(CUSTOM_HTTP_ID)
            val edited = "https://shared.example.com/v2"
            session.prefixesRaw.setTextAndPlaceCursorAtEnd(edited)
            assertTrue(model.requestCustomEditorSave())

            fixture.whileAwaitingCredentials(model::confirmCustomEditorOAuthSave) {
                val routes = listOf("https://shared.example.com/v3")
                fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(prefixTemplates = routes) }
                model.invalidateTarget(target)
                val refreshed = model.await {
                    it.detail.data?.customDefinition?.prefixTemplates == routes
                }
                val editor = checkNotNull(refreshed.customEditor)
                assertFalse(editor.saving)
                assertFalse(editor.oauthConfirmPending)
                assertEquals(edited, session.prefixesRaw.text.toString())
            }
            assertFalse(model.confirmCustomEditorOAuthSave())
            assertTrue(fixture.customUpdateWrites.isEmpty())
            assertTrue(model.requestCustomEditorSave())
            assertTrue(model.confirmCustomEditorOAuthSave())
            val saved = model.await { it.customEditor == null }
            assertEquals(listOf(edited), saved.detail.data?.customDefinition?.prefixTemplates)
            assertEquals(1, fixture.customUpdateWrites.size)
        }

    @Test
    fun losingAccessBeforeDispatchKeepsTheEditorOpenAndBlocksRetry() =
        withIsolatedEditorModel { fixture, model ->
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            val session = model.openEditSession(CUSTOM_HTTP_ID)
            session.displayName.setTextAndPlaceCursorAtEnd("Billing")
            fixture.whileAwaitingCredentials(model::requestCustomEditorSave) {
                fixture.removeCustomConnector(CUSTOM_HTTP_ID)
                model.invalidateTarget(target)
                val denied = model.await { it.detail.failure == ConnectorReadFailure.Unavailable }
                val editor = checkNotNull(denied.customEditor)
                assertFalse(editor.saving)
                assertEquals(SaveProblem.Unavailable, editor.problem)
                assertEquals("Billing", session.displayName.text.toString())
            }
            assertFalse(model.requestCustomEditorSave())
            assertTrue(fixture.customUpdateWrites.isEmpty())
        }

    @Test
    fun successfulRenameCannotRestoreRevokedEditAccess() =
        withCustomModel(oauthHttpConnector()) { fixture, model ->
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            val session = model.openEditSession(CUSTOM_HTTP_ID)
            session.displayName.setTextAndPlaceCursorAtEnd("Billing")
            fixture.whileAwaitingUpdateReply(model::requestCustomEditorSave) {
                setAccessAndAwaitCanEdit(fixture, model, target, "viewer", canEdit = false)
                // Observe the receipt without a follow-up read repairing stale permissions.
                model.pause()
            }
            val saved = model.await { it.customEditor == null }
            assertEquals(false, saved.detail.data?.customDefinition?.canEdit)
            model.resume()
            assertFalse(model.openCustomEdit(CUSTOM_HTTP_ID))
            assertEquals(1, fixture.customUpdateWrites.size)
        }

    private suspend fun ConnectorApiFixture.whileAwaitingUpdateReply(
        submit: () -> Boolean,
        refresh: suspend () -> Unit,
    ) {
        val receipt = LatchGate()
        onCustomUpdateReply = { receipt.hold(10) }
        releaseLatches(receipt.release) {
            assertTrue(submit())
            receipt.started.awaitReady()
            refresh()
        }
    }

    @Test
    fun unchangedRefreshAllowsDispatchAndMatchingReadbackWaitsForReceipt() =
        withIsolatedEditorModel { fixture, model ->
            val (target, initial) = model.selectCustom(CUSTOM_HTTP_ID, requireAccounts = true)
            val session = model.openEditSession(CUSTOM_HTTP_ID)
            val edited = "https://shared.example.com/v2"
            session.prefixesRaw.setTextAndPlaceCursorAtEnd(edited)
            assertTrue(model.requestCustomEditorSave())

            val receipt = LatchGate()
            fixture.onCustomUpdateReply = { receipt.hold(10) }
            releaseLatches(receipt.release) {
                fixture.whileAwaitingCredentials(model::confirmCustomEditorOAuthSave) {
                    model.invalidateTarget(target)
                    val same = model.await {
                        it.detail.confirmedAt != initial.detail.confirmedAt &&
                            it.customConnectors.confirmedAt != initial.customConnectors.confirmedAt
                    }
                    assertTrue(same.customEditor!!.saving)
                }
                receipt.started.awaitReady()
                model.invalidateTarget(target)
                val updated = model.await {
                    it.detail.data?.customDefinition?.prefixTemplates == listOf(edited)
                }
                val editor = checkNotNull(updated.customEditor)
                assertTrue(editor.saving)
                assertTrue(editor.oauthConfirmPending)
                assertFalse(model.confirmCustomEditorOAuthSave())
            }
            model.await { it.customEditor == null }
            assertEquals(1, fixture.customUpdateWrites.size)
        }

    @Test
    fun oauthConfirmationOnlySurvivesAnUnchangedDefinition() =
        withCustomModel(oauthHttpConnector()) { fixture, model ->
            val (target, initial) = model.selectCustom(CUSTOM_HTTP_ID)
            val session = model.openEditSession(CUSTOM_HTTP_ID)
            val edited = "https://shared.example.com/v2"
            session.prefixesRaw.setTextAndPlaceCursorAtEnd(edited)
            assertTrue(model.requestCustomEditorSave())

            model.invalidateTarget(target)
            val same = model.awaitCustomRefresh {
                it.detail.confirmedAt != initial.detail.confirmedAt
            }
            assertTrue(same.customEditor!!.oauthConfirmPending)

            fixture.updateCustomConnector(CUSTOM_HTTP_ID) {
                it.copy(prefixTemplates = listOf("https://shared.example.com/v3"))
            }
            model.invalidateTarget(target)
            val changed = model.awaitCustomRefresh { it.customEditor?.oauthConfirmPending == false }
            assertEquals(edited, session.prefixesRaw.text.toString())
            assertTrue(changed.customEditor!!.session.canSubmit)
            assertFalse(model.confirmCustomEditorOAuthSave())

            assertTrue(model.requestCustomEditorSave())
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) {
                it.copy(prefixTemplates = listOf(edited))
            }
            model.invalidateTarget(target)
            model.await { it.customEditor?.oauthConfirmPending == false }
            assertFalse(session.canSubmit)
            assertFalse(model.confirmCustomEditorOAuthSave())
            assertTrue(fixture.customUpdateWrites.isEmpty())
        }

    @Test
    fun oauthConfirmationRejectsAnInvalidOrReplacedDraft() =
        withCustomModel(oauthHttpConnector()) { fixture, model ->
            model.selectCustom(CUSTOM_HTTP_ID)
            val session = model.openEditSession(CUSTOM_HTTP_ID)
            session.oauthScopesRaw.setTextAndPlaceCursorAtEnd("read write")
            assertTrue(model.requestCustomEditorSave())
            session.displayName.setTextAndPlaceCursorAtEnd("")
            assertFalse(model.confirmCustomEditorOAuthSave())
            assertFalse(model.uiState.value.customEditor!!.oauthConfirmPending)

            session.displayName.setTextAndPlaceCursorAtEnd("Billing")
            assertTrue(model.requestCustomEditorSave())
            session.displayName.setTextAndPlaceCursorAtEnd("Another name")
            assertFalse(model.confirmCustomEditorOAuthSave())
            assertFalse(model.uiState.value.customEditor!!.oauthConfirmPending)
            assertTrue(fixture.customUpdateWrites.isEmpty())
        }

    @Test
    fun realtimeRevocationAndUnavailableDismissOAuthConfirmationAndRecoverWhenRestored() =
        withCustomModel(oauthHttpConnector()) { fixture, model ->
            val (target, _) = model.selectCustom(CUSTOM_HTTP_ID)

            val session = model.openEditSession(CUSTOM_HTTP_ID)
            session.oauthScopesRaw.setTextAndPlaceCursorAtEnd("read write")
            assertTrue(model.requestCustomEditorSave())
            model.await { it.customEditor?.oauthConfirmPending == true }

            // Live revocation to viewer dismisses the OAuth confirmation dialog immediately.
            setAccessAndAwaitCanEdit(fixture, model, target, "viewer", canEdit = false) {
                it.customEditor?.oauthConfirmPending == false
            }
            assertFalse(model.uiState.value.customEditor!!.statusIsError)
            assertFalse(model.confirmCustomEditorOAuthSave())

            // Restore editor access, re-open OAuth confirmation, then lose access (404).
            setAccessAndAwaitCanEdit(fixture, model, target, "editor", canEdit = true)
            assertTrue(model.requestCustomEditorSave())
            model.await { it.customEditor?.oauthConfirmPending == true }

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            model.invalidateTarget(target)
            val unavailable = model.awaitCustomRefresh {
                it.customEditor?.problem == SaveProblem.Unavailable &&
                    it.customEditor.oauthConfirmPending == false
            }
            assertEquals(ConnectorReadFailure.Unavailable, unavailable.detail.failure)
            assertFalse(model.requestCustomEditorSave())
            assertFalse(model.confirmCustomEditorOAuthSave())

            // Re-sharing the connector restores confirmed detail and clears Unavailable.
            fixture.addCustomConnector(oauthHttpConnector())
            model.invalidateTarget(target)
            model.await {
                it.customEditor?.session?.baseline?.canEdit == true &&
                    it.customEditor.problem == null
            }
        }

    @Test
    fun customEditorClearsOAuthClientSecretOnCloseReplaceSaveAndOnCleared() {
        var clearedSession: CustomConnectorEditorSession? = null
        withCustomModel { _, model ->
            val closedSession = model.openOAuthSession("secret-on-close")
            model.closeCustomEditor()
            assertEquals("", closedSession.oauthClientSecret.text.toString())

            val replacedSession = model.openOAuthSession("secret-on-replace")
            val savedSession = model.openCreateSession()
            assertEquals("", replacedSession.oauthClientSecret.text.toString())

            savedSession.displayName.setTextAndPlaceCursorAtEnd("Saved OAuth")
            savedSession.prefixesRaw.setTextAndPlaceCursorAtEnd("https://saved.example.com/v1")
            savedSession.selectAuthMode(AuthMode.OAuth)
            savedSession.oauthAuthorizationUrl.setTextAndPlaceCursorAtEnd(
                "https://auth.example.com/authorize",
            )
            savedSession.oauthTokenUrl.setTextAndPlaceCursorAtEnd("https://auth.example.com/token")
            savedSession.oauthClientId.setTextAndPlaceCursorAtEnd("client-save")
            savedSession.oauthClientSecret.setTextAndPlaceCursorAtEnd("secret-on-save")
            model.saveAndAwaitCreation()
            assertEquals("", savedSession.oauthClientSecret.text.toString())

            clearedSession = model.openOAuthSession("secret-on-clear")
        }
        assertEquals("", checkNotNull(clearedSession).oauthClientSecret.text.toString())
    }
}
