package ai.okou.android.instructions

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.settings.PersonalInstructions as WirePersonalInstructions
import ai.okou.android.api.generated.settings.SettingsApi
import ai.okou.android.api.generated.settings.UpdateInstructionsRequest
import ai.okou.android.auth.WorkspaceIdentity
import kotlinx.serialization.Serializable

@Serializable
data class PersonalInstructions(
    val orgId: String,
    val userId: String,
    val content: String,
    val updatedAt: String,
    val version: String,
)

interface PersonalInstructionsService {
    suspend fun personalInstructions(): PersonalInstructions

    suspend fun updatePersonalInstructions(content: String, ifVersion: String): PersonalInstructions
}

class CanonicalPersonalInstructionsService
internal constructor(
    private val transport: ApiTransport,
    private val api: ApiTransport.Service<SettingsApi>,
    private val identity: WorkspaceIdentity,
) : PersonalInstructionsService {
    constructor(
        transport: ApiTransport,
        identity: WorkspaceIdentity,
    ) : this(transport, transport.createService<SettingsApi>(), identity)

    override suspend fun personalInstructions(): PersonalInstructions =
        transport.read(api) { personalInstructions(it) }.toDomain().owned()

    override suspend fun updatePersonalInstructions(
        content: String,
        ifVersion: String,
    ): PersonalInstructions =
        transport
            .write(api) {
                updatePersonalInstructions(it, UpdateInstructionsRequest(content, ifVersion))
            }
            .toDomain()
            .owned()

    private fun PersonalInstructions.owned(): PersonalInstructions {
        if (orgId != identity.workspaceId || userId != identity.userId)
            throw ApiFailure.IncompatibleResponse()
        return this
    }
}

private fun WirePersonalInstructions.toDomain(): PersonalInstructions =
    PersonalInstructions(
        orgId = orgId,
        userId = userId,
        content = content,
        updatedAt = updatedAt,
        version = version,
    )
