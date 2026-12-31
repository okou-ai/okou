package ai.okou.android

import ai.okou.android.instructions.PersonalInstructions
import ai.okou.android.instructions.PersonalInstructionsService
import ai.okou.android.settings.*

/** Test sessions opt in to tools, proactive preferences and account recovery independently. */
internal open class TestWorkspaceSettingsService(
    settings: WorkspaceSettingsService,
    private val recovery: AssistantRecoveryService = TestAssistantRecoveryService(),
) : WorkspaceSettingsService by settings {
    override val builtInTools: BuiltInToolsService? = null
    override val proactivePreferences: ProactivePreferencesService? = null

    override suspend fun userModels() = recovery.userModels()

    override suspend fun recoverySubscriptions() = recovery.recoverySubscriptions()

    override suspend fun recoveryBilling() = recovery.recoveryBilling()

    override suspend fun resetSubscription(accountId: String, idempotencyKey: String) =
        recovery.resetSubscription(accountId, idempotencyKey)
}

class TestPersonalInstructionsService(
    var read: suspend () -> PersonalInstructions = {
        error("Instructions are not enabled in this fixture")
    },
) : PersonalInstructionsService {
    override suspend fun personalInstructions() = read()

    override suspend fun updatePersonalInstructions(
        content: String,
        ifVersion: String,
    ): PersonalInstructions = error("Instruction writes are not enabled in this fixture")
}
