package ai.okou.android

import android.os.Bundle
import androidx.test.filters.AbstractFilter
import kotlin.math.abs
import org.junit.runner.Description

/** Selected by AndroidJUnitRunner's filter argument only for the CI device matrix. */
class DeviceShardFilter(arguments: Bundle) : AbstractFilter() {
    private val index = requireNotNull(arguments.getString("okouShardIndex")).toInt()
    private val count = requireNotNull(arguments.getString("okouShardCount")).toInt()

    init {
        require(index in 0 until count) { "Invalid device shard $index of $count" }
    }

    override fun evaluateTest(description: Description): Boolean {
        if (count == 3) {
            // Balance the ~10-19s tests off shard 1 so all three shards finish together.
            if (runsOnShardZero(description)) return index == 0
            if (runsOnShardTwo(description)) return index == 2
        }
        // Match AndroidJUnitRunner's partition, widening before abs to handle Int.MIN_VALUE.
        return (abs(description.hashCode().toLong()) % count).toInt() == index
    }

    private fun runsOnShardZero(description: Description): Boolean =
        description.className == NativeTextSendTest::class.java.name &&
            description.methodName ==
                NativeTextSendTest::
                        newAndExistingTextKeepNativeImeBackRecreationAndCanonicalAcceptance
                    .name

    private fun runsOnShardTwo(description: Description): Boolean =
        when (description.className) {
            NativeMediaPlaybackTest::class.java.name ->
                description.methodName ==
                    NativeMediaPlaybackTest::
                            exoPlayerStreamsVideoCachesAcrossSignatureRotationAndPlaysAudioOnApi35
                        .name
            NativeShellTest::class.java.name ->
                description.methodName ==
                    NativeShellTest::
                            paletteAndLanguageChangesRecreateTheListAndReloadMemberPreferences
                        .name
            else -> false
        }

    override fun describe(): String = "Device shard $index of $count"
}
