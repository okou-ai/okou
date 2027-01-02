package ai.okou.android

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat

fun parseBuildCommitSha(raw: String): String {
    val sha = raw.trim()
    require(Regex("[0-9a-f]{40}").matches(sha)) {
        "Packaged build commit SHA must contain 40 lowercase hexadecimal characters"
    }
    return sha
}

object PackagedBuildCommit {
    @Volatile private var cached: String? = null

    fun read(assets: AssetManager): String {
        android.os.Trace.beginSection(if (cached == null) "commit:cold" else "commit:cached")
        return try { cached ?: synchronized(this) { cached ?: readUncached(assets).also { cached = it } } } finally { android.os.Trace.endSection() }
    }

    private fun readUncached(assets: AssetManager): String =
        assets.open("build_commit_sha.txt").bufferedReader().use {
            parseBuildCommitSha(it.readText())
        }
}

data class InstalledVersion(val name: String, val code: Long, val updatedAtMillis: Long?)

fun readInstalledVersion(context: Context): InstalledVersion {
    val packageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, 0)
        }
    return InstalledVersion(
        checkNotNull(packageInfo.versionName),
        PackageInfoCompat.getLongVersionCode(packageInfo),
        packageInfo.lastUpdateTime.takeIf { it > packageInfo.firstInstallTime },
    )
}
