package ai.okou.android

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class WideDetailExpandHost {
    private var activeTokens by mutableStateOf<Set<Any>>(emptySet())

    val expanded: Boolean
        get() = activeTokens.isNotEmpty()

    fun acquire(): Any = Any().also { token -> activeTokens = activeTokens + token }

    fun release(token: Any) {
        if (token in activeTokens) activeTokens = activeTokens - token
    }
}

val LocalWideDetailExpandHost = compositionLocalOf<WideDetailExpandHost?> { null }
