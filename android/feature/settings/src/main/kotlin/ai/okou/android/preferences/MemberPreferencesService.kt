package ai.okou.android.preferences

import ai.okou.android.api.generated.UpdatePreferencesRequest
import ai.okou.android.api.generated.UserPreferences

interface MemberPreferencesService {
    suspend fun preferences(): UserPreferences

    suspend fun updatePreferences(update: UpdatePreferencesRequest): UserPreferences
}
