package ai.okou.android.share

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Build
import android.os.Process

fun ownProviderAuthorities(context: Context): Set<String> =
    try {
        val packageInfo =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PROVIDERS.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_PROVIDERS,
                )
            }
        packageInfo.providers
            .orEmpty()
            .flatMap { it.authority.orEmpty().split(';') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    } catch (_: PackageManager.NameNotFoundException) {
        emptySet()
    }

/** Local filter only. Check provider ownership with SharedContentUriPolicy before any read. */
fun Uri.isExternalContentCandidate(packageName: String): Boolean =
    externalContentAuthority(packageName) != null

/** Use for one delivery or read batch. URI grants and MIME types still vary by path. */
class SharedContentUriPolicy(private val context: Context) {
    private val ownAuthorities by
        lazy(LazyThreadSafetyMode.NONE) { ownProviderAuthorities(context) }
    private val allowedByAuthority = hashMapOf<String, Boolean>()

    fun allows(uri: Uri): Boolean {
        val authority = uri.externalContentAuthority(context.packageName) ?: return false
        return allowedByAuthority.getOrPut(authority) {
            isAllowedProvider(context, authority, ownAuthorities)
        }
    }
}

fun isAllowedSharedUri(
    context: Context,
    uri: Uri,
    ownAuthorities: Set<String> = ownProviderAuthorities(context),
): Boolean {
    val authority = uri.externalContentAuthority(context.packageName) ?: return false
    return isAllowedProvider(context, authority, ownAuthorities)
}

private fun Uri.externalContentAuthority(packageName: String): String? {
    if (!scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true)) return null
    val bareAuthority =
        authority?.substringAfterLast('@')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (
        bareAuthority.equals(packageName, ignoreCase = true) ||
            bareAuthority.startsWith("$packageName.", ignoreCase = true)
    ) {
        return null
    }
    return bareAuthority
}

private fun isAllowedProvider(
    context: Context,
    authority: String,
    ownAuthorities: Set<String>,
): Boolean {
    if (ownAuthorities.any { it.equals(authority, ignoreCase = true) }) return false
    val resolved = resolveContentProviderCompat(context.packageManager, authority)
    if (
        resolved != null &&
            (resolved.packageName == context.packageName ||
                resolved.applicationInfo?.uid == Process.myUid())
    ) {
        return false
    }
    return true
}

private fun resolveContentProviderCompat(
    packageManager: PackageManager,
    authority: String,
): ProviderInfo? {
    // Pass 0 flags via the int overload so API 26+ devices and Robolectric resolve consistently.
    @Suppress("DEPRECATION")
    return packageManager.resolveContentProvider(authority, 0)
}
