package ai.okou.android.auth

import ai.okou.android.rememberDestinationActivated
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImage
import coil3.compose.AsyncImageModelEqualityDelegate
import coil3.compose.LocalAsyncImageModelEqualityDelegate
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest

/** Where an uploaded logo or photo stands; an identity without an upload has none. */
enum class IdentityUpload {
    Loading,
    Shown,
    Failed,
}

/** An uploaded logo or photo, cropped to its avatar; it waits for the page before the network. */
@OptIn(ExperimentalCoilApi::class)
@Composable
fun UploadedIdentityImage(
    url: String,
    modifier: Modifier,
    onChange: (IdentityUpload) -> Unit,
) {
    val context = LocalPlatformContext.current
    val allowNetwork = rememberDestinationActivated(url)
    val currentAllowNetwork by rememberUpdatedState(allowNetwork)
    val request =
        remember(context, url, allowNetwork) {
            ImageRequest.Builder(context)
                .data(url)
                .networkCachePolicy(
                    if (allowNetwork) CachePolicy.ENABLED else CachePolicy.DISABLED,
                )
                .build()
        }
    CompositionLocalProvider(
        LocalAsyncImageModelEqualityDelegate provides AsyncImageModelEqualityDelegate.AllProperties,
    ) {
        AsyncImage(
            model = request,
            contentDescription = null,
            modifier = modifier,
            contentScale = ContentScale.Crop,
            onLoading = { onChange(IdentityUpload.Loading) },
            onSuccess = { onChange(IdentityUpload.Shown) },
            onError = { if (currentAllowNetwork) onChange(IdentityUpload.Failed) },
        )
    }
}
