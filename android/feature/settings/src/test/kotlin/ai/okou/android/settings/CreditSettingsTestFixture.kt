package ai.okou.android.settings

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope

internal abstract class CreditSettingsTestFixture : SettingsModelTestFixture() {
    protected val changes = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
    protected val usage = WorkspaceSettingsRealtimeInvalidation(creditUsage = true)
    protected val billing = WorkspaceSettingsRealtimeInvalidation(billing = true)
    protected val resync = WorkspaceSettingsRealtimeInvalidation(resync = true)
    protected val member = WorkspaceMemberProfile("user-1", "alex@example.com", "Alex")

    protected fun TestScope.creditModel(
        api: SettingsTestApi,
        service: WorkspaceSettingsService,
        readAdmin: suspend () -> Boolean = { true },
    ) =
        settings(
            api,
            admin = true,
            service = service,
            readWorkspaceAdmin = readAdmin,
            realtimeInvalidations = changes,
        )

    protected suspend fun TestScope.invalidate(change: WorkspaceSettingsRealtimeInvalidation) {
        runStep { changes.emit(change) }
    }

    protected inner class CreditService(delegate: WorkspaceSettingsService) :
        WorkspaceSettingsService by delegate {
        var profile = member
        var packReads = 0
        var billingReads = 0
        var directoryReads = 0
        var accountReads = 0
        var awaitPack: suspend () -> Unit = {}
        var awaitDirectory: suspend () -> Unit = {}
        var awaitBilling: suspend () -> Unit = {}

        override suspend fun usagePackCredits(): UsagePackCreditsResponse {
            awaitPack()
            val remaining = 100L - ++packReads
            return UsagePackCreditsResponse(
                UsagePackCredits(remaining, remaining, 0),
                listOf(UsagePackMemberCredits(member.userId, remaining, remaining, 0)),
            )
        }

        override suspend fun recoveryBilling(): WorkspaceBillingSummary {
            val remaining = 200.0 - ++billingReads
            awaitBilling()
            return WorkspaceBillingSummary(remaining)
        }

        override suspend fun orgMembers(): List<WorkspaceMemberProfile> {
            directoryReads++
            val snapshot = profile
            awaitDirectory()
            return listOf(snapshot, WorkspaceMemberProfile("user-2", "sam@example.com"))
        }

        override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
            accountReads++
            return ModelAccountSubscriptions(emptyList())
        }
    }
}
