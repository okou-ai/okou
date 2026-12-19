package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_OAUTH_ATTEMPT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.FixtureCustomHeaderInjection
import ai.okou.android.FixtureCustomOAuthConfig
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.api.ApiFailure
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val CUSTOM_HTTP_ID = "44444444-4444-4444-8444-444444444441"
private const val CUSTOM_MCP_ID = "44444444-4444-4444-8444-444444444442"
private const val CUSTOM_FEISHU_ID = "44444444-4444-4444-8444-444444444443"
private const val CUSTOM_HTTP_ACCOUNT = "55555555-5555-4555-8555-555555555551"
private const val CUSTOM_MCP_INCOMPLETE = "55555555-5555-4555-8555-555555555552"
private const val CUSTOM_MCP_INVALID = "55555555-5555-4555-8555-555555555553"
private const val CUSTOM_FEISHU_ACCOUNT = "55555555-5555-4555-8555-555555555554"

@OptIn(ExperimentalCoroutinesApi::class)
internal class CustomConnectorDirectoryModelTest {
    private fun withCustomModel(
        configure: (ConnectorApiFixture) -> Unit = {},
        clock: TimeSource = TimeSource.Monotonic,
        realtimeInvalidations: Flow<ConnectorRealtimeInvalidation> = emptyFlow(),
        onAccountChanged: ((ConnectorTarget, String?) -> Unit)? = null,
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) = runBlocking {
        ConnectorApiFixture().use { fixture ->
            configure(fixture)
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
                Dispatchers.setMain(main)
                try {
                    withContext(main) {
                        val store = ViewModelStore()
                        val model =
                            ViewModelProvider.create(
                                    store,
                                    viewModelFactory {
                                        initializer {
                                            ConnectorModel(
                                                fixture.service,
                                                { true },
                                                clock = clock,
                                                snapshotClock = clock,
                                                realtimeInvalidations = realtimeInvalidations,
                                                onAccountChanged = onAccountChanged,
                                            ) {
                                                throw AssertionError(
                                                    "Unexpected session failure",
                                                    it,
                                                )
                                            }
                                        }
                                    },
                                )[ConnectorModel::class]
                        val modelJob = model.viewModelScope.coroutineContext.job
                        try {
                            model.setOpen(true)
                            model.await {
                                it.connected.data != null && it.customConnectors.data != null
                            }
                            exercise(fixture, model)
                        } finally {
                            store.clear()
                            withContext(NonCancellable) { modelJob.join() }
                        }
                    }
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }
    }

    private suspend fun ConnectorModel.await(predicate: (ConnectorUiState) -> Boolean) =
        withTimeout(10.seconds) { uiState.first(predicate) }

    @Test
    fun integrationManagedFeishuIsHiddenFromCatalogConnectedOverviewAndDirectDetail() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        kind = "http",
                        prefixTemplates = listOf("https://billing.internal/v1"),
                        accessMode = "viewer",
                        accessOwner = false,
                    ),
                )
                fixture.addCustomAccount(
                    connectionId = CUSTOM_HTTP_ACCOUNT,
                    customConnectorId = CUSTOM_HTTP_ID,
                    name = "Prod billing",
                    email = "billing@internal.example",
                )
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_FEISHU_ID,
                        slug = "_feishu",
                        displayName = "Feishu",
                        authMode = "oauth",
                        providerAdapter = "feishu",
                        managedConnected = true,
                        managedAccountId = CUSTOM_FEISHU_ACCOUNT,
                    ),
                )
                fixture.addCustomAccount(
                    connectionId = CUSTOM_FEISHU_ACCOUNT,
                    customConnectorId = CUSTOM_FEISHU_ID,
                    name = "Feishu Workspace",
                    email = "feishu@example.com",
                    authMethod = "oauth",
                )
            },
        ) { fixture, model ->
            val loaded = model.await {
                it.connected.data != null && it.customConnectors.data != null
            }
            val visibleCustomIds = loaded.userCustomConnectors.orEmpty().map { it.id }
            assertEquals(listOf(CUSTOM_HTTP_ID), visibleCustomIds)

            val visibleConnected = checkNotNull(loaded.visibleConnected)
            assertTrue(ConnectorTarget.Custom(CUSTOM_HTTP_ID) in visibleConnected)
            assertFalse(ConnectorTarget.Custom(CUSTOM_FEISHU_ID) in visibleConnected)

            val directError = runCatching {
                fixture.service.customDetail(CUSTOM_FEISHU_ID)
            }
                .exceptionOrNull()
            assertEquals(404, (directError as? ApiFailure.Http)?.status)

            model.select(ConnectorTarget.Custom(CUSTOM_FEISHU_ID))
            val unavailable = model.await {
                it.target == ConnectorTarget.Custom(CUSTOM_FEISHU_ID) &&
                    it.detail.failure == ConnectorReadFailure.Unavailable
            }
            assertNull(unavailable.detail.data)
        }

    @Test
    fun customDetailAndAccountsMapReconnectReasonsMetadataAndHidePermissions() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_MCP_ID,
                        slug = "_docs_mcp",
                        displayName = "Docs MCP",
                        kind = "mcp",
                        endpoint = "https://mcp.internal/sse",
                        prefixTemplates = emptyList(),
                        authMode = "manual",
                        accessMode = "editor",
                        accessOwner = false,
                        fields =
                            listOf(
                                FixtureCustomField("api_key", "API Key", kind = "secret"),
                                FixtureCustomField("tenant", "Tenant", kind = "variable"),
                            ),
                    ),
                )
                fixture.addCustomAccount(
                    connectionId = CUSTOM_MCP_INCOMPLETE,
                    customConnectorId = CUSTOM_MCP_ID,
                    name = "Staging MCP",
                    email = "staging@mcp.internal",
                    reconnectReason = "configuration_incomplete",
                    missingRequiredFields = listOf("api_key"),
                    configuredFieldKeys = listOf("tenant"),
                )
                fixture.addCustomAccount(
                    connectionId = CUSTOM_MCP_INVALID,
                    customConnectorId = CUSTOM_MCP_ID,
                    name = "Broken MCP",
                    email = "broken@mcp.internal",
                    reconnectReason = "configuration_invalid",
                    isDefault = false,
                )
            },
        ) { _, model ->
            val target = ConnectorTarget.Custom(CUSTOM_MCP_ID)
            model.select(target)
            val state = model.await {
                it.target == target && it.detail.data != null && it.accounts.data != null
            }
            val detail = checkNotNull(state.detail.data)
            assertFalse(detail.hasPermissions)
            assertEquals(ConnectorPermissionAccess.Denied, state.permissionAccess)
            val custom = checkNotNull(detail.customDefinition)
            assertEquals(CustomConnectorKind.Mcp, custom.kind)
            assertEquals("https://mcp.internal/sse", custom.endpoint)
            assertEquals(
                CustomConnectorAccess(CustomConnectorAccessMode.Editor, owner = false),
                custom.access,
            )

            val byId = checkNotNull(state.accounts.data).associateBy { it.id }
            val incomplete = checkNotNull(byId[CUSTOM_MCP_INCOMPLETE])
            assertEquals(ConnectorAccountStatus.SetupIncomplete, incomplete.status)
            assertEquals(listOf("api_key"), incomplete.missingRequiredFields)
            assertEquals(listOf("tenant"), incomplete.configuredFieldKeys)
            val invalid = checkNotNull(byId[CUSTOM_MCP_INVALID])
            assertEquals(ConnectorAccountStatus.SetupUnavailable, invalid.status)
        }

    @Test
    fun customAccountManualAuthPolicyRenameAndDisconnectRefreshDirectoryAndDetail() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        kind = "http",
                        prefixTemplates = listOf("https://billing.internal/v1"),
                        authMode = "manual",
                        fields = listOf(FixtureCustomField("api_key", "API Key")),
                        headerInjections =
                            listOf(
                                FixtureCustomHeaderInjection(
                                    name = "Authorization",
                                    valueTemplate = "Basic {{secrets.api_key}}",
                                ),
                            ),
                    ),
                )
            },
        ) { fixture, model ->
            val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            model.select(target)
            model.await {
                it.target == target && it.detail.data != null && it.accounts.data != null
            }

            model.openCustomAuthorization(connectionId = null, addingAccount = false)
            assertNotNull(model.customAuthorization.state.value)
            model.customAuthorization.submitValues(mapOf("api_key" to "YWxpY2U6c2VjcmV0"))
            val authorized = model.await { it.action?.result == ConnectorResult.Authorized }
            assertEquals(1, authorized.accounts.data?.size)
            assertTrue(authorized.visibleConnected?.containsKey(target) == true)
            val accountId = checkNotNull(authorized.accounts.data).single().id
            assertEquals(accountId, authorized.action?.target?.connectionId)
            assertEquals(1, fixture.customValuesWrites.size)
            model.dismissAction()

            model.setMemberPolicy(accountId, ConnectorAccountPolicyChoice.Deny)
            model.await {
                it.accounts.data?.single { account -> account.id == accountId }?.policy?.enabled ==
                    false
            }
            assertEquals(listOf(accountId to "deny"), fixture.policyWriteChoices.toList())

            model.rename(accountId, "Production Billing")
            val renamed = model.await {
                it.action?.result == ConnectorResult.Renamed &&
                    it.accounts.data?.singleOrNull()?.displayName == "Production Billing"
            }
            assertEquals("Production Billing", renamed.accounts.data?.single()?.displayName)
            model.dismissAction()

            model.prepareDisconnect(accountId)
            model.await { it.impact?.read?.data != null }
            model.disconnect(accountId)
            val disconnected = model.await {
                it.action?.result == ConnectorResult.Disconnected &&
                    it.accounts.data?.isEmpty() == true &&
                    it.visibleConnected?.containsKey(target) == false
            }
            assertEquals(target, disconnected.detail.data?.entry?.target)
        }

    @Test
    fun realtimeInvalidationRefreshesCustomConnectorCatalogAndSelectedDetail() {
        val realtime = MutableSharedFlow<ConnectorRealtimeInvalidation>()
        withCustomModel(realtimeInvalidations = realtime) { fixture, model ->
            model.await { it.connected.data != null && it.customConnectors.data != null }
            assertTrue(model.uiState.value.userCustomConnectors.orEmpty().isEmpty())

            fixture.addCustomConnector(
                FixtureCustomConnector(
                    id = CUSTOM_HTTP_ID,
                    slug = "_billing",
                    displayName = "Billing API",
                    prefixTemplates = listOf("https://billing.internal"),
                ),
            )
            fixture.addCustomAccount(
                connectionId = CUSTOM_HTTP_ACCOUNT,
                customConnectorId = CUSTOM_HTTP_ID,
                name = "Initial account",
            )
            val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            realtime.emit(ConnectorRealtimeInvalidation(targets = setOf(target)))
            model.await {
                it.userCustomConnectors?.any { connector -> connector.id == CUSTOM_HTTP_ID } ==
                    true && it.visibleConnected?.containsKey(target) == true
            }

            model.select(target)
            model.await {
                it.target == target &&
                    it.accounts.data?.singleOrNull()?.displayName == "Initial account"
            }
            fixture.setAccountName(CUSTOM_HTTP_ACCOUNT, "Updated remotely")
            realtime.emit(ConnectorRealtimeInvalidation(targets = setOf(target)))
            val updated = model.await {
                it.accounts.data?.singleOrNull()?.displayName == "Updated remotely"
            }
            assertEquals("Updated remotely", updated.accounts.data?.single()?.displayName)
        }
    }

    @Test
    fun customScopeTabEntryWithholdsExpiredCustomSnapshotWhileKeepingBrowse() {
        val clock = TestTimeSource()
        withCustomModel(
            clock = clock,
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                    ),
                )
            },
        ) { _, model ->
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
    fun switchingTargetsDuringCustomReceiptReadbackDoesNotClobberNewSession() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        authMode = "none",
                        fields = emptyList(),
                    ),
                )
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_MCP_ID,
                        slug = "_docs_mcp",
                        displayName = "Docs MCP",
                        kind = "mcp",
                        endpoint = "https://mcp.internal/sse",
                        prefixTemplates = emptyList(),
                        authMode = "none",
                        fields = emptyList(),
                    ),
                )
            },
        ) { fixture, model ->
            val firstTarget = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            val secondTarget = ConnectorTarget.Custom(CUSTOM_MCP_ID)
            model.select(firstTarget)
            model.await {
                it.target == firstTarget &&
                    it.detail.data != null &&
                    it.accounts.data != null &&
                    it.connected.data != null &&
                    it.customConnectors.data != null
            }

            // Hold post-receipt readAccounts(firstTarget) while switching to secondTarget and
            // opening a fresh customAuthorization session there.
            val readbackStarted = CompletableDeferred<Unit>()
            val readbackGate = CountDownLatch(1)
            fixture.onAccountListReply = {
                readbackStarted.complete(Unit)
                readbackGate.await()
            }
            try {
                model.openCustomAuthorization(connectionId = null, addingAccount = false)
                model.customAuthorization.submitValues(emptyMap())
                withTimeout(10.seconds) { readbackStarted.await() }
                fixture.onAccountListReply = null
                assertFalse(model.customAuthorization.canDismiss)
                val pendingReceipt =
                    checkNotNull(model.customAuthorization.state.value?.authorizedConnectionId)
                // Concurrent account actions stay blocked while custom receipt readback runs.
                model.openCustomAuthorization(connectionId = null, addingAccount = false)
                assertEquals(
                    pendingReceipt,
                    model.customAuthorization.state.value?.authorizedConnectionId,
                )

                model.select(secondTarget)
                model.await {
                    it.target == secondTarget && it.detail.data != null && it.accounts.data != null
                }
                model.openCustomAuthorization(connectionId = null, addingAccount = false)
                assertEquals(CUSTOM_MCP_ID, model.customAuthorization.state.value?.connector?.id)

                readbackGate.countDown()

                // First target's directory entry is published, while second target's active
                // customAuthorization session stays intact and no stale Authorized action leaks.
                model.await { it.visibleConnected?.containsKey(firstTarget) == true }
                assertEquals(CUSTOM_MCP_ID, model.customAuthorization.state.value?.connector?.id)
                assertEquals(
                    emptyList<ConnectorSavedAccount>(),
                    model.uiState.value.accounts.data,
                )
                assertNull(model.uiState.value.action)
            } finally {
                fixture.onAccountListReply = null
                readbackGate.countDown()
            }
        }

    @Test
    fun directoryCustomOAuthNativeReturnWakesReceiptCheckAndReconcilesAccount() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        authMode = "oauth",
                        fields = emptyList(),
                    ),
                )
            },
        ) { fixture, model ->
            val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            model.select(target)
            model.await {
                it.target == target && it.detail.data != null && it.accounts.data != null
            }

            model.openCustomAuthorization(connectionId = null, addingAccount = false)
            model.customAuthorization.startOAuth()
            val browserStep =
                withTimeout(10.seconds) {
                    model.customAuthorization.state
                        .mapNotNull { it?.step as? CustomConnectorAuthorizationStep.Browser }
                        .first()
                }
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, browserStep.attemptId)
            model.customAuthorization.openBrowser { true }

            assertFalse(model.onNativeAuthorizationReturn("99999999-9999-4999-8999-999999999999"))
            assertNull(model.uiState.value.action?.result)

            fixture.addCustomAccount(
                connectionId = CUSTOM_HTTP_ACCOUNT,
                customConnectorId = CUSTOM_HTTP_ID,
                name = "OAuth Billing",
                authMethod = "oauth",
            )
            fixture.oauthCompletion = CUSTOM_HTTP_ACCOUNT
            assertTrue(model.onNativeAuthorizationReturn(CONNECTOR_OAUTH_ATTEMPT.uppercase()))

            val authorized = model.await { it.action?.result == ConnectorResult.Authorized }
            assertEquals(target, authorized.action?.target?.target)
            assertEquals(CUSTOM_HTTP_ACCOUNT, authorized.action?.target?.connectionId)
            assertEquals(listOf(CUSTOM_HTTP_ACCOUNT), authorized.accounts.data?.map { it.id })
            assertTrue(authorized.visibleConnected?.containsKey(target) == true)
            assertNull(model.customAuthorization.state.value)
        }

    @Test
    fun ownerShareUpdatesAccessMetadataAndRejectsNoOpOrNonOwner() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        accessMode = "private",
                        accessOwner = true,
                    ),
                )
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_MCP_ID,
                        slug = "_docs_mcp",
                        displayName = "Docs MCP",
                        kind = "mcp",
                        endpoint = "https://mcp.example/sse",
                        prefixTemplates = emptyList(),
                        authMode = "none",
                        accessMode = "editor",
                        accessOwner = false,
                        fields = emptyList(),
                    ),
                )
            },
        ) { fixture, model ->
            val ownerTarget = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            model.select(ownerTarget)
            model.await {
                it.target == ownerTarget &&
                    it.detail.data?.customDefinition != null &&
                    it.userCustomByTarget?.containsKey(ownerTarget) == true
            }

            assertFalse(
                model.shareCustomConnector(CUSTOM_HTTP_ID, CustomConnectorAccessMode.Private),
            )
            assertTrue(fixture.customShareWrites.isEmpty())

            assertTrue(model.shareCustomConnector(CUSTOM_HTTP_ID, CustomConnectorAccessMode.Viewer))
            val shared = model.await { it.action?.result == ConnectorResult.CustomShared }
            assertEquals(
                listOf(CUSTOM_HTTP_ID to "viewer"),
                fixture.customShareWrites.toList(),
            )
            assertEquals(
                CustomConnectorAccessMode.Viewer,
                shared.detail.data?.customDefinition?.access?.mode,
            )
            assertEquals(
                CustomConnectorAccessMode.Viewer,
                shared.userCustomByTarget?.get(ownerTarget)?.access?.mode,
            )
            model.dismissAction()

            // Switch to non-owner editor target: sharing is rejected locally.
            val nonOwnerTarget = ConnectorTarget.Custom(CUSTOM_MCP_ID)
            model.select(nonOwnerTarget)
            model.await { it.target == nonOwnerTarget && it.detail.data?.customDefinition != null }
            assertFalse(
                model.shareCustomConnector(CUSTOM_MCP_ID, CustomConnectorAccessMode.Private),
            )
            assertEquals(1, fixture.customShareWrites.size)
        }

    @Test
    fun shareHandles403OwnershipRefreshAnd404ConnectorEviction() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        accessMode = "viewer",
                        accessOwner = true,
                    ),
                )
            },
        ) { fixture, model ->
            val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            model.select(target)
            model.await {
                it.target == target &&
                    it.detail.data?.customDefinition != null &&
                    it.userCustomByTarget?.containsKey(target) == true
            }

            // 403 refreshes stale ownership without removing connector locally.
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessOwner = false) }
            assertTrue(model.shareCustomConnector(CUSTOM_HTTP_ID, CustomConnectorAccessMode.Editor))
            val forbidden = model.await {
                it.action?.busy == false && it.action.problem == ConnectorProblem.Failed
            }
            assertEquals(ConnectorProblem.Failed, forbidden.action?.problem)
            val refreshed = model.await {
                it.detail.data?.customDefinition?.access?.owner == false &&
                    it.userCustomByTarget?.get(target)?.access?.owner == false
            }
            assertTrue(refreshed.userCustomByTarget?.containsKey(target) == true)
            model.dismissAction()

            // Restore ownership locally, then delete remotely to exercise 404 eviction.
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessOwner = true) }
            model.invalidateRealtime(
                targets = setOf(target),
                accountAccessChanged = false,
                resync = false,
            )
            model.await {
                it.detail.data?.customDefinition?.access?.owner == true &&
                    it.userCustomByTarget?.get(target)?.access?.owner == true
            }

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            assertTrue(
                model.shareCustomConnector(CUSTOM_HTTP_ID, CustomConnectorAccessMode.Private),
            )
            val missing = model.await {
                it.action?.busy == false &&
                    it.action.problem == ConnectorProblem.ConnectorUnavailable
            }
            assertEquals(ConnectorReadFailure.Unavailable, missing.detail.failure)
            assertFalse(target in checkNotNull(missing.userCustomByTarget))
        }

    @Test
    fun ownerDeleteEvictsConnectorNotifiesAccountChangeAndWorksBeforeAccountsLoad() {
        val changed = mutableListOf<Pair<ConnectorTarget, String?>>()
        val accountsGate = CountDownLatch(1)
        withCustomModel(
            configure = { fixture ->
                fixture.accountsReplyGate = accountsGate
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        accessMode = "viewer",
                        accessOwner = true,
                    ),
                )
                fixture.addCustomAccount(
                    connectionId = CUSTOM_HTTP_ACCOUNT,
                    customConnectorId = CUSTOM_HTTP_ID,
                    name = "Prod Billing",
                )
            },
            onAccountChanged = { target, connectionId -> changed += target to connectionId },
        ) { fixture, model ->
            try {
                val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
                model.select(target)
                model.await {
                    it.target == target &&
                        it.detail.data?.customDefinition != null &&
                        it.userCustomByTarget?.containsKey(target) == true &&
                        it.visibleConnected?.containsKey(target) == true
                }
                assertNull(model.uiState.value.accounts.data)

                assertTrue(model.deleteCustomConnector(CUSTOM_HTTP_ID))
                val deleted = model.await { it.action?.result == ConnectorResult.CustomDeleted }
                assertEquals(listOf(CUSTOM_HTTP_ID), fixture.customDeleteRequests.toList())
                assertFalse(target in checkNotNull(deleted.userCustomByTarget))
                assertFalse(target in checkNotNull(deleted.visibleConnected))
                assertNull(deleted.permissions.failure)
                assertNull(deleted.permissions.confirmedAt)
                assertEquals(listOf(target to null), changed)
            } finally {
                accountsGate.countDown()
            }
        }
    }

    @Test
    fun deleteHandles403ByPreservingAnd404ByConvergingToDeleted() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        accessMode = "viewer",
                        accessOwner = true,
                    ),
                )
            },
        ) { fixture, model ->
            val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            model.select(target)
            model.await {
                it.target == target &&
                    it.detail.data?.customDefinition != null &&
                    it.userCustomByTarget?.containsKey(target) == true
            }

            // 403 keeps local definition intact and refreshes ownership.
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessOwner = false) }
            assertTrue(model.deleteCustomConnector(CUSTOM_HTTP_ID))
            model.await {
                it.action?.busy == false && it.action.problem == ConnectorProblem.Failed
            }
            val refreshed = model.await {
                it.detail.data?.customDefinition?.access?.owner == false &&
                    it.userCustomByTarget?.get(target)?.access?.owner == false
            }
            assertTrue(refreshed.userCustomByTarget?.containsKey(target) == true)
            model.dismissAction()

            // Uncertain 503 after server deletion also reconciles connected overview.
            fixture.addCustomAccount(
                connectionId = CUSTOM_HTTP_ACCOUNT,
                customConnectorId = CUSTOM_HTTP_ID,
                name = "Prod Billing",
            )
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessOwner = true) }
            model.invalidateRealtime(
                targets = setOf(target),
                accountAccessChanged = true,
                resync = false,
            )
            model.await {
                it.detail.data?.customDefinition?.access?.owner == true &&
                    it.userCustomByTarget?.get(target)?.access?.owner == true &&
                    it.visibleConnected?.containsKey(target) == true &&
                    it.accounts.data?.singleOrNull()?.id == CUSTOM_HTTP_ACCOUNT
            }

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            fixture.customDeleteStatus = 503
            assertTrue(model.deleteCustomConnector(CUSTOM_HTTP_ID))
            model.await {
                it.action?.busy == false && it.action.problem == ConnectorProblem.Failed
            }
            model.await {
                it.detail.failure == ConnectorReadFailure.Unavailable &&
                    it.userCustomByTarget?.containsKey(target) == false &&
                    it.visibleConnected?.containsKey(target) == false
            }
            model.dismissAction()

            // Re-seed and delete remotely so DELETE gets 404 and converges cleanly.
            fixture.customDeleteStatus = null
            fixture.addCustomConnector(
                FixtureCustomConnector(
                    id = CUSTOM_HTTP_ID,
                    slug = "_billing",
                    displayName = "Billing API",
                    accessMode = "viewer",
                    accessOwner = true,
                ),
            )
            model.invalidateRealtime(
                targets = setOf(target),
                accountAccessChanged = false,
                resync = false,
            )
            model.await {
                it.detail.data?.customDefinition?.access?.owner == true &&
                    it.userCustomByTarget?.get(target)?.access?.owner == true
            }

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            assertTrue(model.deleteCustomConnector(CUSTOM_HTTP_ID))
            val deleted = model.await { it.action?.result == ConnectorResult.CustomDeleted }
            assertFalse(target in checkNotNull(deleted.userCustomByTarget))
        }

    @Test
    fun createCustomConnectorSupportsHttpManualMcpAutomaticAndInlineInvalidPrefix() =
        withCustomModel { fixture, model ->
            model.await { it.customConnectors.data != null }

            assertTrue(model.openCustomCreate())
            val session = checkNotNull(model.uiState.value.customEditor?.session)
            session.displayName.setTextAndPlaceCursorAtEnd("Payments API")
            session.prefixesRaw.setTextAndPlaceCursorAtEnd("http://insecure.example.com")
            session.selectAuthMode(CustomConnectorAuthMode.Manual)
            session.addInjection()
            session.setInjectionTarget(
                session.injections[1].id,
                CustomConnectorInjectionTarget.Query,
            )
            session.injections[1].nameState.setTextAndPlaceCursorAtEnd("env")
            session.injections[1].valueTemplateState.setTextAndPlaceCursorAtEnd("prod")

            model.pickCustomEditorIcon {
                CustomConnectorIconResult.Success(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL)
            }
            model.await {
                it.customEditor?.iconLoading == false &&
                    it.customEditor.session.iconDataUrl == VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
            }

            // Invalid prefix URL routes to structured InvalidPrefix error without closing editor.
            assertTrue(model.requestCustomEditorSave())
            val invalid = model.await {
                it.customEditor?.saving == false &&
                    it.customEditor.problem == CustomConnectorSaveProblem.InvalidPrefix
            }
            assertNotNull(invalid.customEditor)

            // Editing prefixes clears the inline error and retry succeeds.
            session.prefixesRaw.setTextAndPlaceCursorAtEnd("https://payments.example.com/v1")
            model.clearCustomEditorInvalidPrefix()
            assertNull(model.uiState.value.customEditor?.problem)

            assertTrue(model.requestCustomEditorSave())
            val createdState = model.await {
                it.customEditor == null && it.createdCustomConnector != null
            }
            val created = checkNotNull(createdState.createdCustomConnector)
            assertEquals("Payments API", created.displayName)
            assertEquals(CustomConnectorKind.Http, created.kind)
            assertEquals(created.target, createdState.target)
            assertTrue(createdState.userCustomByTarget?.containsKey(created.target) == true)

            val wireCreate = fixture.customCreateWrites.last()
            assertEquals(1, wireCreate["storageVersion"]?.jsonPrimitive?.content?.toInt())
            assertEquals(
                VALID_CUSTOM_CONNECTOR_PNG_DATA_URL,
                wireCreate["iconDataUrl"]?.jsonPrimitive?.content,
            )
            assertEquals(
                "Bearer {{secrets.secret}}",
                wireCreate["headerInjections"]
                    ?.jsonArray
                    ?.firstOrNull()
                    ?.jsonObject
                    ?.get("valueTemplate")
                    ?.jsonPrimitive
                    ?.content,
            )
            assertEquals(
                "env",
                wireCreate["queryInjections"]
                    ?.jsonArray
                    ?.firstOrNull()
                    ?.jsonObject
                    ?.get("name")
                    ?.jsonPrimitive
                    ?.content,
            )
            model.consumeCreatedCustomConnector(created.id)
            assertNull(model.uiState.value.createdCustomConnector)

            // Create MCP Automatic connector as well.
            assertTrue(model.openCustomCreate())
            val mcpSession = checkNotNull(model.uiState.value.customEditor?.session)
            mcpSession.selectKind(CustomConnectorKind.Mcp)
            mcpSession.displayName.setTextAndPlaceCursorAtEnd("Docs MCP")
            mcpSession.mcpEndpoint.setTextAndPlaceCursorAtEnd("https://mcp.example.com/mcp")
            assertEquals(CustomConnectorAuthMode.Automatic, mcpSession.authMode)
            assertTrue(model.requestCustomEditorSave())
            val mcpCreated = model.await {
                it.customEditor == null && it.createdCustomConnector != null
            }
            assertEquals(CustomConnectorKind.Mcp, mcpCreated.createdCustomConnector?.kind)
            assertEquals(
                CustomConnectorAuthMode.Automatic,
                mcpCreated.createdCustomConnector?.authMode,
            )
        }

    @Test
    fun updateCustomConnectorHandlesIconOptionalityEditorPermissionsAndOAuthDisconnectConfirmation() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_oauth_billing",
                        displayName = "OAuth Billing",
                        kind = "http",
                        prefixTemplates = listOf("https://billing.example.com/v1"),
                        authMode = "oauth",
                        providerAdapter = "standard",
                        iconDataUrl = VALID_CUSTOM_CONNECTOR_PNG_DATA_URL,
                        accessMode = "editor",
                        accessOwner = false,
                        oauthConfig =
                            FixtureCustomOAuthConfig(
                                clientId = "client-1",
                                authorizationUrl = "https://auth.example.com/authorize",
                                tokenUrl = "https://auth.example.com/token",
                                scopes = listOf("read"),
                            ),
                    ),
                )
                fixture.addCustomAccount(
                    connectionId = CUSTOM_HTTP_ACCOUNT,
                    customConnectorId = CUSTOM_HTTP_ID,
                    name = "Prod OAuth",
                    authMethod = "oauth",
                )
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_MCP_ID,
                        slug = "_viewer_mcp",
                        displayName = "Viewer MCP",
                        kind = "mcp",
                        endpoint = "https://viewer.example.com/mcp",
                        prefixTemplates = emptyList(),
                        authMode = "none",
                        accessMode = "viewer",
                        accessOwner = false,
                    ),
                )
            },
        ) { fixture, model ->
            // Non-owner viewer cannot open edit.
            val viewerTarget = ConnectorTarget.Custom(CUSTOM_MCP_ID)
            model.select(viewerTarget)
            model.await { it.target == viewerTarget && it.detail.data?.customDefinition != null }
            assertFalse(model.openCustomEdit(CUSTOM_MCP_ID))

            // Non-owner editor CAN open edit.
            val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            model.select(target)
            model.await {
                it.target == target &&
                    it.detail.data?.customDefinition != null &&
                    it.accounts.data?.size == 1
            }
            assertTrue(model.openCustomEdit(CUSTOM_HTTP_ID))
            val session = checkNotNull(model.uiState.value.customEditor?.session)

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
            assertTrue(model.openCustomEdit(CUSTOM_HTTP_ID))
            val breakingSession = checkNotNull(model.uiState.value.customEditor?.session)
            model.removeCustomEditorIcon()
            breakingSession.oauthScopesRaw.setTextAndPlaceCursorAtEnd("read write")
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
            val removeWrite = fixture.customUpdateWrites.last().second
            assertEquals(JsonNull, removeWrite["iconDataUrl"])
        }

    @Test
    fun updateCustomConnectorReconciles403And404Failures() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_billing",
                        displayName = "Billing API",
                        kind = "http",
                        prefixTemplates = listOf("https://billing.example.com/v1"),
                        authMode = "none",
                        accessMode = "editor",
                        accessOwner = false,
                    ),
                )
            },
        ) { fixture, model ->
            val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            model.select(target)
            model.await { it.target == target && it.detail.data?.customDefinition != null }

            assertTrue(model.openCustomEdit(CUSTOM_HTTP_ID))
            val session = checkNotNull(model.uiState.value.customEditor?.session)
            session.displayName.setTextAndPlaceCursorAtEnd("Billing Edited")

            // 403 while access remains editor (e.g. missing connector:write) retains Forbidden
            // across the follow-up readback.
            val readsBefore = fixture.customConnectorRequests.get()
            val detailConfirmedBefore = model.uiState.value.detail.confirmedAt
            fixture.customUpdateStatus = 403
            assertTrue(model.requestCustomEditorSave())
            val capabilityForbidden = model.await {
                it.customEditor?.saving == false &&
                    fixture.customConnectorRequests.get() > readsBefore &&
                    it.customConnectors.startedAt == null &&
                    it.detail.confirmedAt != detailConfirmedBefore &&
                    it.detail.startedAt == null
            }
            assertEquals(
                CustomConnectorSaveProblem.Forbidden,
                capabilityForbidden.customEditor?.problem,
            )
            assertEquals(true, capabilityForbidden.customEditor?.session?.baseline?.canEdit)
            fixture.customUpdateStatus = null

            // Revoke edit access on server -> 403 surfaces Forbidden and refreshes baseline
            // canEdit=false.
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessMode = "viewer") }
            assertTrue(model.requestCustomEditorSave())
            val forbidden = model.await {
                it.customEditor?.saving == false &&
                    it.customEditor.problem == CustomConnectorSaveProblem.Forbidden &&
                    it.customEditor.session.baseline?.canEdit == false
            }
            assertEquals(
                "Billing Edited",
                forbidden.customEditor?.session?.displayName?.text.toString(),
            )

            // Restore edit permission, then delete remotely -> 404 surfaces Unavailable and evicts
            // from catalog.
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessMode = "editor") }
            model.invalidateRealtime(
                targets = setOf(target),
                accountAccessChanged = false,
                resync = false,
            )
            model.await {
                it.customEditor?.session?.baseline?.canEdit == true &&
                    it.customEditor.problem == null
            }

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            assertTrue(model.requestCustomEditorSave())
            val missing = model.await {
                it.customEditor?.saving == false &&
                    it.customEditor.problem == CustomConnectorSaveProblem.Unavailable &&
                    it.userCustomByTarget?.containsKey(target) == false
            }
            assertEquals(ConnectorReadFailure.Unavailable, missing.detail.failure)
            assertFalse(model.requestCustomEditorSave())
        }

    @Test
    fun updateAutomaticMcpEndpointRefreshesConnectedOverviewAndAccounts() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_MCP_ID,
                        slug = "_auto_mcp",
                        displayName = "Auto MCP",
                        kind = "mcp",
                        endpoint = "https://old-mcp.example.com/mcp",
                        prefixTemplates = emptyList(),
                        authMode = "automatic",
                        accessMode = "private",
                        accessOwner = true,
                    ),
                )
                fixture.addCustomAccount(
                    connectionId = CUSTOM_HTTP_ACCOUNT,
                    customConnectorId = CUSTOM_MCP_ID,
                    name = "Auto MCP Account",
                    authMethod = "automatic",
                )
            },
        ) { fixture, model ->
            val target = ConnectorTarget.Custom(CUSTOM_MCP_ID)
            model.select(target)
            model.await {
                it.target == target &&
                    it.detail.data?.customDefinition != null &&
                    it.visibleConnected?.containsKey(target) == true
            }
            val overviewBefore = fixture.overviewRequests.get()

            assertTrue(model.openCustomEdit(CUSTOM_MCP_ID))
            val session = checkNotNull(model.uiState.value.customEditor?.session)
            session.mcpEndpoint.setTextAndPlaceCursorAtEnd("https://new-mcp.example.com/mcp")
            assertTrue(model.requestCustomEditorSave())

            val refreshed = model.await {
                it.customEditor == null &&
                    fixture.overviewRequests.get() > overviewBefore &&
                    it.connected.startedAt == null &&
                    it.visibleConnected?.containsKey(target) == false &&
                    it.accounts.data?.isEmpty() == true
            }
            assertEquals(
                "https://new-mcp.example.com/mcp",
                refreshed.detail.data?.customDefinition?.endpoint,
            )
        }

    @Test
    fun realtimeRevocationAndUnavailableDismissOAuthConfirmationAndRecoverWhenRestored() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_HTTP_ID,
                        slug = "_oauth_shared",
                        displayName = "Shared OAuth",
                        kind = "http",
                        prefixTemplates = listOf("https://shared.example.com/v1"),
                        authMode = "oauth",
                        providerAdapter = "standard",
                        accessMode = "editor",
                        accessOwner = false,
                        oauthConfig =
                            FixtureCustomOAuthConfig(
                                clientId = "client-shared",
                                authorizationUrl = "https://auth.example.com/authorize",
                                tokenUrl = "https://auth.example.com/token",
                                scopes = listOf("read"),
                            ),
                    ),
                )
            },
        ) { fixture, model ->
            val target = ConnectorTarget.Custom(CUSTOM_HTTP_ID)
            model.select(target)
            model.await { it.target == target && it.detail.data?.customDefinition != null }

            assertTrue(model.openCustomEdit(CUSTOM_HTTP_ID))
            val session = checkNotNull(model.uiState.value.customEditor?.session)
            session.oauthScopesRaw.setTextAndPlaceCursorAtEnd("read write")
            assertTrue(model.requestCustomEditorSave())
            model.await { it.customEditor?.oauthConfirmPending == true }

            // Live revocation to viewer dismisses the OAuth confirmation dialog immediately.
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessMode = "viewer") }
            model.invalidateRealtime(
                targets = setOf(target),
                accountAccessChanged = false,
                resync = false,
            )
            model.await {
                it.customEditor?.session?.baseline?.canEdit == false &&
                    it.customEditor.oauthConfirmPending == false
            }
            assertFalse(model.confirmCustomEditorOAuthSave())

            // Restore editor access, re-open OAuth confirmation, then lose access (404).
            fixture.updateCustomConnector(CUSTOM_HTTP_ID) { it.copy(accessMode = "editor") }
            model.invalidateRealtime(
                targets = setOf(target),
                accountAccessChanged = false,
                resync = false,
            )
            model.await { it.customEditor?.session?.baseline?.canEdit == true }
            assertTrue(model.requestCustomEditorSave())
            model.await { it.customEditor?.oauthConfirmPending == true }

            fixture.removeCustomConnector(CUSTOM_HTTP_ID)
            model.invalidateRealtime(
                targets = setOf(target),
                accountAccessChanged = false,
                resync = false,
            )
            val unavailable = model.await {
                it.customEditor?.problem == CustomConnectorSaveProblem.Unavailable &&
                    it.customEditor.oauthConfirmPending == false
            }
            assertEquals(ConnectorReadFailure.Unavailable, unavailable.detail.failure)
            assertFalse(model.requestCustomEditorSave())
            assertFalse(model.confirmCustomEditorOAuthSave())

            // Re-sharing the connector restores confirmed detail and clears Unavailable.
            fixture.addCustomConnector(
                FixtureCustomConnector(
                    id = CUSTOM_HTTP_ID,
                    slug = "_oauth_shared",
                    displayName = "Shared OAuth",
                    kind = "http",
                    prefixTemplates = listOf("https://shared.example.com/v1"),
                    authMode = "oauth",
                    providerAdapter = "standard",
                    accessMode = "editor",
                    accessOwner = false,
                    oauthConfig =
                        FixtureCustomOAuthConfig(
                            clientId = "client-shared",
                            authorizationUrl = "https://auth.example.com/authorize",
                            tokenUrl = "https://auth.example.com/token",
                            scopes = listOf("read"),
                        ),
                ),
            )
            model.invalidateRealtime(
                targets = setOf(target),
                accountAccessChanged = false,
                resync = false,
            )
            model.await {
                it.customEditor?.session?.baseline?.canEdit == true &&
                    it.customEditor.problem == null
            }
        }

    @Test
    fun customEditorClearsOAuthClientSecretOnCloseReplaceSaveAndOnCleared() {
        var clearedSession: CustomConnectorEditorSession? = null
        withCustomModel { _, model ->
            assertTrue(model.openCustomCreate())
            val closedSession = checkNotNull(model.uiState.value.customEditor?.session)
            closedSession.selectAuthMode(CustomConnectorAuthMode.OAuth)
            closedSession.oauthClientSecret.setTextAndPlaceCursorAtEnd("secret-on-close")
            model.closeCustomEditor()
            assertEquals("", closedSession.oauthClientSecret.text.toString())

            assertTrue(model.openCustomCreate())
            val replacedSession = checkNotNull(model.uiState.value.customEditor?.session)
            replacedSession.selectAuthMode(CustomConnectorAuthMode.OAuth)
            replacedSession.oauthClientSecret.setTextAndPlaceCursorAtEnd("secret-on-replace")
            assertTrue(model.openCustomCreate())
            assertEquals("", replacedSession.oauthClientSecret.text.toString())

            val savedSession = checkNotNull(model.uiState.value.customEditor?.session)
            savedSession.displayName.setTextAndPlaceCursorAtEnd("Saved OAuth")
            savedSession.prefixesRaw.setTextAndPlaceCursorAtEnd("https://saved.example.com/v1")
            savedSession.selectAuthMode(CustomConnectorAuthMode.OAuth)
            savedSession.oauthAuthorizationUrl.setTextAndPlaceCursorAtEnd(
                "https://auth.example.com/authorize",
            )
            savedSession.oauthTokenUrl.setTextAndPlaceCursorAtEnd("https://auth.example.com/token")
            savedSession.oauthClientId.setTextAndPlaceCursorAtEnd("client-save")
            savedSession.oauthClientSecret.setTextAndPlaceCursorAtEnd("secret-on-save")
            assertTrue(model.requestCustomEditorSave())
            model.await { it.customEditor == null && it.createdCustomConnector != null }
            assertEquals("", savedSession.oauthClientSecret.text.toString())

            assertTrue(model.openCustomCreate())
            val pendingClearSession = checkNotNull(model.uiState.value.customEditor?.session)
            pendingClearSession.selectAuthMode(CustomConnectorAuthMode.OAuth)
            pendingClearSession.oauthClientSecret.setTextAndPlaceCursorAtEnd("secret-on-clear")
            clearedSession = pendingClearSession
        }
        assertEquals("", checkNotNull(clearedSession).oauthClientSecret.text.toString())
    }

    @Test
    fun automaticOAuthStartMapsAllTenErrorCodesAndKeepsProviderUnavailableRetryable() =
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = CUSTOM_MCP_ID,
                        slug = "_mcp_auto",
                        displayName = "Auto MCP",
                        kind = "mcp",
                        endpoint = "https://mcp.example.com/mcp",
                        prefixTemplates = emptyList(),
                        authMode = "automatic",
                        fields = emptyList(),
                    ),
                )
            },
        ) { fixture, model ->
            val target = ConnectorTarget.Custom(CUSTOM_MCP_ID)
            model.select(target)
            model.await {
                it.target == target &&
                    it.detail.data?.customDefinition != null &&
                    it.accounts.data != null
            }
            model.openCustomAuthorization(connectionId = null)
            assertNotNull(model.customAuthorization.state.value)

            val cases =
                listOf(
                    Triple(
                        400,
                        "MCP_OAUTH_AUTHENTICATION_RESPONSE_INVALID",
                        ConnectorProblem.AutomaticOAuthAuthenticationResponseInvalid,
                    ),
                    Triple(
                        400,
                        "MCP_OAUTH_DISCOVERY_INVALID",
                        ConnectorProblem.AutomaticOAuthDiscoveryInvalid,
                    ),
                    Triple(
                        400,
                        "MCP_OAUTH_AUTHORIZATION_UNSUPPORTED",
                        ConnectorProblem.AutomaticOAuthAuthorizationUnsupported,
                    ),
                    Triple(
                        400,
                        "MCP_OAUTH_CLIENT_REGISTRATION_UNAVAILABLE",
                        ConnectorProblem.AutomaticOAuthClientRegistrationUnavailable,
                    ),
                    Triple(
                        400,
                        "MCP_OAUTH_CLIENT_REGISTRATION_REJECTED",
                        ConnectorProblem.AutomaticOAuthClientRegistrationRejected,
                    ),
                    Triple(
                        400,
                        "MCP_OAUTH_CLIENT_REGISTRATION_INVALID",
                        ConnectorProblem.AutomaticOAuthClientRegistrationInvalid,
                    ),
                    Triple(
                        409,
                        "MCP_OAUTH_CLIENT_REGISTRATION_CONFLICT",
                        ConnectorProblem.AutomaticOAuthClientRegistrationConflict,
                    ),
                    Triple(400, "MCP_OAUTH_UNSAFE_URL", ConnectorProblem.AutomaticOAuthUnsafeUrl),
                    Triple(
                        502,
                        "MCP_OAUTH_PROVIDER_UNAVAILABLE",
                        ConnectorProblem.AutomaticOAuthProviderUnavailable,
                    ),
                    Triple(
                        409,
                        "MCP_OAUTH_BINDING_CHANGED",
                        ConnectorProblem.AutomaticOAuthBindingChanged,
                    ),
                )

            for ((status, code, expected) in cases) {
                fixture.customOAuthStartError = status to code
                model.customAuthorization.startOAuth()
                val failed =
                    withTimeout(10.seconds) {
                        model.customAuthorization.state.first {
                            it != null && !it.busy && it.problem == expected
                        }
                    }
                assertEquals(expected, failed?.problem)
                assertTrue(expected.isError)
            }

            // Provider unavailable (502 with error code) stays retryable and succeeds on retry.
            fixture.customOAuthStartError = 502 to "MCP_OAUTH_PROVIDER_UNAVAILABLE"
            model.customAuthorization.startOAuth()
            withTimeout(10.seconds) {
                model.customAuthorization.state.first {
                    it != null &&
                        !it.busy &&
                        it.problem == ConnectorProblem.AutomaticOAuthProviderUnavailable
                }
            }
            fixture.customOAuthStartError = null
            model.customAuthorization.startOAuth()
            model.await { it.action?.result == ConnectorResult.Authorized }
            withTimeout(10.seconds) { model.customAuthorization.state.first { it == null } }

            // Uncoded 502 still resolves to AuthorizationUnconfirmed and blocks duplicate start.
            model.openCustomAuthorization(connectionId = null, addingAccount = true)
            assertNotNull(model.customAuthorization.state.value)
            fixture.customOAuthStartError = 502 to null
            val beforeUncoded = fixture.oauthStartRequests.get()
            model.customAuthorization.startOAuth()
            withTimeout(10.seconds) {
                model.customAuthorization.state.first {
                    it != null &&
                        !it.busy &&
                        it.problem == ConnectorProblem.AuthorizationUnconfirmed
                }
            }
            model.customAuthorization.startOAuth()
            assertEquals(beforeUncoded + 1, fixture.oauthStartRequests.get())
        }
}
