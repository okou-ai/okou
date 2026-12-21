package ai.okou.android.chat

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.banking.BankingApi
import ai.okou.android.api.generated.banking.BankingConnectSession
import ai.okou.android.api.generated.banking.BankingWorkspaceStatus
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusConnection
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusConnectionAccountsItem
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusConnectionRepairInstitutionsItem
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusConnectionStatus
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusGrant
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusGrantStatus
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusSession
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusSessionMode
import ai.okou.android.api.generated.banking.BankingWorkspaceStatusSessionStatus
import ai.okou.android.api.generated.banking.CreateBankingConnectSessionRequest
import ai.okou.android.api.generated.banking.CreateBankingConnectSessionRequestMode
import ai.okou.android.api.generated.banking.RevokeBankingGrantRequest
import ai.okou.android.api.generated.banking.SaveBankingGrantRequest
import ai.okou.android.api.generated.banking.SaveBankingGrantRequestDuration

interface BankingActionService {
    suspend fun status(): BankingWorkspaceSnapshot

    suspend fun connect(
        mode: BankingConnectMode,
        institutionLoginId: String? = null,
    ): BankingConnectSessionResult

    suspend fun save(
        accountIds: List<String>,
        duration: BankingGrantDuration,
        purpose: String,
    ): BankingWorkspaceSnapshot

    suspend fun revoke(): BankingWorkspaceSnapshot
}

/**
 * Canonical banking service backed by the session's shared [ApiTransport] and required [reverify]
 * hook so generated banking wire DTOs stay private to `:feature:banking`.
 */
class CanonicalBankingActionService(
    private val transport: ApiTransport,
    private val reverify: suspend () -> Unit,
) : BankingActionService {
    private val service = transport.createService<BankingApi>()

    override suspend fun status(): BankingWorkspaceSnapshot =
        transport.read(service) { bankingStatus(it) }.toDomain()

    override suspend fun connect(
        mode: BankingConnectMode,
        institutionLoginId: String?,
    ): BankingConnectSessionResult =
        transport
            .write(service) {
                createBankingConnectSession(
                    it,
                    CreateBankingConnectSessionRequest(mode.toWire(), institutionLoginId),
                )
            }
            .toDomain()

    override suspend fun save(
        accountIds: List<String>,
        duration: BankingGrantDuration,
        purpose: String,
    ): BankingWorkspaceSnapshot {
        reverify()
        return transport
            .write(service) {
                saveBankingGrant(
                    it,
                    SaveBankingGrantRequest(accountIds, duration.toWire(), purpose),
                )
            }
            .toDomain()
    }

    override suspend fun revoke(): BankingWorkspaceSnapshot =
        transport.write(service) { revokeBankingGrant(it, RevokeBankingGrantRequest) }.toDomain()
}

private fun BankingWorkspaceStatus.toDomain(): BankingWorkspaceSnapshot =
    BankingWorkspaceSnapshot(
        connection = connection?.toDomain(),
        session = session?.toDomain(),
        grant = grant?.toDomain(),
    )

private fun BankingWorkspaceStatusConnection.toDomain(): BankingConnection =
    BankingConnection(
        id = id,
        status =
            when (status) {
                BankingWorkspaceStatusConnectionStatus.ACTIVE -> BankingConnectionStatus.ACTIVE
                BankingWorkspaceStatusConnectionStatus.REPAIR_REQUIRED ->
                    BankingConnectionStatus.REPAIR_REQUIRED
            },
        accounts = accounts.map(BankingWorkspaceStatusConnectionAccountsItem::toDomain),
        repairInstitutions =
            repairInstitutions.map(
                BankingWorkspaceStatusConnectionRepairInstitutionsItem::toDomain,
            ),
    )

private fun BankingWorkspaceStatusConnectionAccountsItem.toDomain(): BankingAccount =
    BankingAccount(
        id = id,
        name = name,
        institutionName = institutionName,
        type = type,
        last4 = last4,
        repairRequired = repairRequired,
    )

private fun BankingWorkspaceStatusConnectionRepairInstitutionsItem.toDomain():
    BankingRepairInstitution =
    BankingRepairInstitution(
        institutionLoginId = institutionLoginId,
        institutionName = institutionName,
    )

private fun BankingWorkspaceStatusSession.toDomain(): BankingSession =
    BankingSession(
        id = id,
        mode =
            when (mode) {
                BankingWorkspaceStatusSessionMode.CONNECT -> BankingSessionMode.CONNECT
                BankingWorkspaceStatusSessionMode.FIX -> BankingSessionMode.FIX
            },
        status =
            when (status) {
                BankingWorkspaceStatusSessionStatus.PENDING -> BankingSessionStatus.PENDING
                BankingWorkspaceStatusSessionStatus.COMPLETED -> BankingSessionStatus.COMPLETED
                BankingWorkspaceStatusSessionStatus.CANCELLED -> BankingSessionStatus.CANCELLED
                BankingWorkspaceStatusSessionStatus.FAILED -> BankingSessionStatus.FAILED
                BankingWorkspaceStatusSessionStatus.SUPERSEDED -> BankingSessionStatus.SUPERSEDED
            },
        institutionLoginId = institutionLoginId,
    )

private fun BankingWorkspaceStatusGrant.toDomain(): BankingGrant =
    BankingGrant(
        status =
            when (status) {
                BankingWorkspaceStatusGrantStatus.ACTIVE -> BankingGrantStatus.ACTIVE
                BankingWorkspaceStatusGrantStatus.EXPIRED -> BankingGrantStatus.EXPIRED
                BankingWorkspaceStatusGrantStatus.REVOKED -> BankingGrantStatus.REVOKED
            },
        accountIds = accountIds,
        purpose = purpose,
        expiresAt = expiresAt,
    )

private fun BankingConnectSession.toDomain(): BankingConnectSessionResult =
    BankingConnectSessionResult(sessionId = sessionId, url = url)

private fun BankingConnectMode.toWire(): CreateBankingConnectSessionRequestMode =
    when (this) {
        BankingConnectMode.CONNECT -> CreateBankingConnectSessionRequestMode.CONNECT
        BankingConnectMode.FIX -> CreateBankingConnectSessionRequestMode.FIX
    }

private fun BankingGrantDuration.toWire(): SaveBankingGrantRequestDuration =
    when (this) {
        BankingGrantDuration.VALUE_1H -> SaveBankingGrantRequestDuration.VALUE_1H
        BankingGrantDuration.VALUE_24H -> SaveBankingGrantRequestDuration.VALUE_24H
        BankingGrantDuration.VALUE_7D -> SaveBankingGrantRequestDuration.VALUE_7D
        BankingGrantDuration.VALUE_30D -> SaveBankingGrantRequestDuration.VALUE_30D
    }
