package ai.okou.android.share

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplicationPackageManager

@Implements(className = "android.app.ApplicationPackageManager")
class SharePackageManagerShadow : ShadowApplicationPackageManager() {
    var providerQueries = 0
        private set

    val resolutions = mutableListOf<String>()

    fun resetCounts() {
        providerQueries = 0
        resolutions.clear()
    }

    @Implementation
    override fun getPackageInfo(packageName: String, flags: Int): PackageInfo? {
        if (flags and PackageManager.GET_PROVIDERS != 0) providerQueries++
        return super.getPackageInfo(packageName, flags)
    }

    @Implementation(minSdk = 33)
    protected fun getPackageInfo(
        packageName: String,
        flags: PackageManager.PackageInfoFlags,
    ): PackageInfo {
        if (flags.value and PackageManager.GET_PROVIDERS.toLong() != 0L) providerQueries++
        return super.getPackageInfo(packageName, flags)
    }

    @Implementation
    override fun resolveContentProvider(name: String, flags: Int): ProviderInfo? {
        resolutions += name
        return super.resolveContentProvider(name, flags)
    }
}
