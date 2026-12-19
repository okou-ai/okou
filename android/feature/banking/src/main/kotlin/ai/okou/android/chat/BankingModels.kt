package ai.okou.android.chat

enum class BankingConnectionStatus {
    ACTIVE,
    REPAIR_REQUIRED,
}

data class BankingAccount(
    val id: String,
    val name: String?,
    val institutionName: String?,
    val type: String?,
    val last4: String?,
    val repairRequired: Boolean,
)

data class BankingRepairInstitution(
    val institutionLoginId: String,
    val institutionName: String?,
)

data class BankingConnection(
    val id: String,
    val status: BankingConnectionStatus,
    val accounts: List<BankingAccount>,
    val repairInstitutions: List<BankingRepairInstitution>,
)

enum class BankingSessionMode {
    CONNECT,
    FIX,
}

enum class BankingSessionStatus {
    PENDING,
    COMPLETED,
    CANCELLED,
    FAILED,
    SUPERSEDED,
}

data class BankingSession(
    val id: String,
    val mode: BankingSessionMode,
    val status: BankingSessionStatus,
    val institutionLoginId: String?,
)

enum class BankingGrantStatus {
    ACTIVE,
    EXPIRED,
    REVOKED,
}

data class BankingGrant(
    val status: BankingGrantStatus,
    val accountIds: List<String>,
    val purpose: String?,
    val expiresAt: String?,
)

data class BankingWorkspaceSnapshot(
    val connection: BankingConnection?,
    val session: BankingSession?,
    val grant: BankingGrant?,
)

enum class BankingConnectMode {
    CONNECT,
    FIX,
}

data class BankingConnectSessionResult(
    val sessionId: String,
    val url: String,
)

enum class BankingGrantDuration {
    VALUE_1H,
    VALUE_24H,
    VALUE_7D,
    VALUE_30D,
}
