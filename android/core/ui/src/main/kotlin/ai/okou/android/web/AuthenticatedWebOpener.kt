package ai.okou.android.web

import androidx.compose.runtime.compositionLocalOf
import okhttp3.HttpUrl

data class AuthenticatedWebOpener(
    val canOpen: (HttpUrl) -> Boolean,
    val open: (HttpUrl, String) -> Unit,
)

val LocalAuthenticatedWebOpener = compositionLocalOf<AuthenticatedWebOpener?> { null }
