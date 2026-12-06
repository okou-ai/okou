package ai.okou.android.updates

private val androidVersionPattern = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")
private val installedAndroidVersionPattern =
    Regex("([0-9]+\\.[0-9]+\\.[0-9]+)(?:\\+[0-9a-f]{7,40})?")

fun isAndroidVersion(version: String): Boolean =
    version.length <= 64 && androidVersionPattern.matches(version)

/**
 * Extract the canonical x.y.z release version from an installed VERSION_NAME, stripping optional
 * +<hex_sha> SemVer build metadata stamped on manual main builds.
 */
fun canonicalInstalledAndroidVersion(version: String): String? =
    if (version.length <= 64) {
        installedAndroidVersionPattern.matchEntire(version)?.groupValues?.get(1)
    } else {
        null
    }

/** Stable x.y.z policy ordering, independent of Android's internal APK versionCode. */
fun compareAndroidVersions(left: String, right: String): Int? {
    if (!isAndroidVersion(left) || !isAndroidVersion(right)) return null
    val rightParts = right.split('.')
    for ((index, part) in left.split('.').withIndex()) {
        val value = part.trimStart('0')
        val other = rightParts[index].trimStart('0')
        val comparison =
            value.length.compareTo(other.length).takeIf { it != 0 } ?: value.compareTo(other)
        if (comparison != 0) return comparison.compareTo(0)
    }
    return 0
}
