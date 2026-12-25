package ai.okou.android.api

import kotlinx.serialization.json.Json

val OkouJson = Json { ignoreUnknownKeys = true }

val OkouPersistenceJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}
