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

fun isAllowedSharedUri(
    context: Context,
    uri: Uri,
    ownAuthorities: Set<String> = ownProviderAuthorities(context),
): Boolean {
    if (!uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true)) return false
    val bareAuthority =
        uri.authority?.substringAfterLast('@')?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val packageName = context.packageName
    if (
        bareAuthority.equals(packageName, ignoreCase = true) ||
            bareAuthority.startsWith("$packageName.", ignoreCase = true)
    ) {
        return false
    }
    if (ownAuthorities.any { it.equals(bareAuthority, ignoreCase = true) }) return false
    val resolved = resolveContentProviderCompat(context.packageManager, bareAuthority)
    if (
        resolved != null &&
            (resolved.packageName == packageName ||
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
