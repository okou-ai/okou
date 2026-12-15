package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.generated.BankingConnectSession
import ai.okou.android.api.generated.BankingWorkspaceStatus
import ai.okou.android.api.generated.CreateBankingConnectSessionRequest
import ai.okou.android.api.generated.RevokeBankingGrantRequest
import ai.okou.android.api.generated.SaveBankingGrantRequest

/** Session-authenticated transport; mutations are deliberately never retried. */
class BankingActionService internal constructor(private val api: ApiClient) {
    internal suspend fun status(): BankingWorkspaceStatus = api.read { bankingStatus(it) }

    internal suspend fun connect(body: CreateBankingConnectSessionRequest): BankingConnectSession =
        api.write {
            createBankingConnectSession(it, body)
        }

    internal suspend fun save(body: SaveBankingGrantRequest): BankingWorkspaceStatus {
        api.reverify()
        return api.write { saveBankingGrant(it, body) }
    }

    internal suspend fun revoke(): BankingWorkspaceStatus = api.write {
        revokeBankingGrant(it, RevokeBankingGrantRequest)
    }
}
