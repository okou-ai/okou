package ai.okou.android.settings

import android.content.res.AssetManager
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
internal data class OpenSourceLicenseEntry(
    val id: String,
    val name: String,
    val coordinates: List<String>,
    val sources: List<String>,
    val version: String?,
    val authors: List<String>,
    val copyright: List<String>,
    val website: String?,
    val licenseNames: List<String>,
    val licenses: List<String>,
    val notices: List<String>,
) {
    val projectUrl
        get() =
            website
                ?.takeIf { it.startsWith("https://", ignoreCase = true) }
                ?.toHttpUrlOrNull()
                ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }

    fun matches(query: String): Boolean =
        name.contains(query, ignoreCase = true) ||
            sequenceOf(coordinates, sources, authors, copyright, licenseNames).any { values ->
                values.any { it.contains(query, ignoreCase = true) }
            }
}

@Serializable
internal data class OpenSourceLicenseCatalog(
    val entries: List<OpenSourceLicenseEntry>,
    val texts: Map<String, String>,
)

internal fun parseOpenSourceLicenseCatalog(raw: String): OpenSourceLicenseCatalog {
    val catalog = Json.decodeFromString<OpenSourceLicenseCatalog>(raw)
    require(
        catalog.entries.isNotEmpty() &&
            catalog.entries.distinctBy { it.id }.size == catalog.entries.size &&
            catalog.entries.all { entry ->
                entry.licenses.isNotEmpty() &&
                    (entry.licenses + entry.notices).all(catalog.texts::containsKey)
            },
    ) {
        "Invalid packaged license catalog"
    }
    return catalog
}

internal object PackagedOpenSourceLicenses {
    private val firstRead = Mutex()

    @Volatile
    var cached: OpenSourceLicenseCatalog? = null
        private set

    internal fun setCachedForTest(catalog: OpenSourceLicenseCatalog?) {
        cached = catalog
    }

    suspend fun read(assets: AssetManager): Result<OpenSourceLicenseCatalog> =
        withContext(Dispatchers.IO) {
            firstRead.withLock {
                cached?.let {
                    return@withLock Result.success(it)
                }
                try {
                    val catalog =
                        assets.open("open_source_licenses.json").bufferedReader().use {
                            parseOpenSourceLicenseCatalog(it.readText())
                        }
                    cached = catalog
                    Result.success(catalog)
                } catch (error: IOException) {
                    Result.failure(error)
                } catch (error: IllegalArgumentException) {
                    Result.failure(error)
                }
            }
        }
}
