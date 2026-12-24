package ai.okou.android.auth

import ai.okou.android.OkouMonogramAvatar
import ai.okou.android.R
import ai.okou.android.designsystem.components.identity.okouWorkspaceLogoShape
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.rememberDestinationActivated
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.ScaleFactor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImage
import coil3.compose.AsyncImageModelEqualityDelegate
import coil3.compose.LocalAsyncImageModelEqualityDelegate
import coil3.compose.LocalPlatformContext
import coil3.request.CachePolicy
import coil3.request.ImageRequest

/** Where an uploaded logo or photo stands; an identity without an upload has none. */
internal enum class IdentityUpload {
    Loading,
    Shown,
    Failed,
}

/**
 * iOS `OkouWorkspaceLogo`: an uploaded logo as the admin drew it, or the workspace's deterministic
 * Web texture with its initial. The neutral `state-hover` tile stands in only while an upload loads
 * or before the workspace is known ([name] is null), so a workspace never shows another one's mark
 * first; a loaded upload keeps its own transparency, with no tile behind it. An upload that fails
 * falls back to the texture. [shape] is a rounded square with a corner of a quarter of the size,
 * and a circle where the logo sits concentric in the inbox header's round control.
 */
@Composable
internal fun WorkspaceLogo(
    id: String,
    name: String?,
    uploadedImageUrl: String?,
    size: Dp,
    shape: Shape = okouWorkspaceLogoShape(size),
) {
    var upload by
        remember(uploadedImageUrl) {
            mutableStateOf(if (uploadedImageUrl == null) null else IdentityUpload.Loading)
        }
    val showsDefault = name != null && (upload == null || upload == IdentityUpload.Failed)
    val initial = remember(name) { name?.let(::workspaceInitial) }
    val ratio = if (initial != null && wideScript.containsMatchIn(initial)) 0.44f else 0.5f
    val colorway = remember(id) { workspaceColorway(id) }
    OkouMonogramAvatar(
        initial = initial.takeIf { showsDefault },
        size = size,
        contentColor = colorway.letter,
        containerColor =
            if (name == null || upload == IdentityUpload.Loading) LocalOkouColors.current.fillHover
            else Color.Transparent,
        initialStyle =
            MaterialTheme.typography.titleMedium.copy(
                fontSize = with(LocalDensity.current) { (size * ratio).toSp() },
                fontWeight = FontWeight.SemiBold,
                lineHeight = TextUnit.Unspecified,
            ),
        shape = shape,
    ) {
        if (showsDefault) {
            Image(
                painterResource(colorway.texture),
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                contentScale = workspaceTextureCrop,
            )
        }
        if (name != null && uploadedImageUrl != null) {
            UploadedIdentityImage(uploadedImageUrl, Modifier.matchParentSize()) { upload = it }
        }
    }
}

/** An uploaded logo or photo, cropped to its avatar; it waits for the page before the network. */
@OptIn(ExperimentalCoilApi::class)
@Composable
internal fun UploadedIdentityImage(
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

private val generatedWorkspaceName = Regex("workspace-[0-9a-f]{8}", RegexOption.IGNORE_CASE)
private val grapheme = Regex("\\X")
private val letterOrNumber = Regex("[\\p{L}\\p{N}]")
private val wideScript = Regex("[\\p{sc=Han}\\p{sc=Hiragana}\\p{sc=Katakana}\\p{sc=Hangul}]")

internal fun workspaceInitial(name: String): String? {
    val trimmed = name.trim()
    if (generatedWorkspaceName.matches(trimmed)) return null
    val initial =
        grapheme.findAll(trimmed).firstOrNull { letterOrNumber.containsMatchIn(it.value) }?.value
            ?: return null
    val uppercase = initial.uppercase()
    // Keep the first grapheme whole, including initials such as ß that expand in uppercase.
    return if (grapheme.matches(uppercase)) uppercase else initial
}

private data class WorkspaceColorway(@DrawableRes val texture: Int, val letter: Color)

// Web displays the shared texture at 160%, centered inside the workspace tile.
internal val workspaceTextureCrop =
    object : ContentScale {
        override fun computeScaleFactor(srcSize: Size, dstSize: Size): ScaleFactor {
            val crop = ContentScale.Crop.computeScaleFactor(srcSize, dstSize)
            return ScaleFactor(crop.scaleX * 1.6f, crop.scaleY * 1.6f)
        }
    }

// Match the Web colorway order and letter colors in core/src/workspace-logo.ts.
private val workspaceColorways =
    listOf(
        WorkspaceColorway(R.drawable.avatar_texture_dash_pink_pink, Color(0xFF6E485B)),
        WorkspaceColorway(R.drawable.avatar_texture_dash_coral_red, Color(0xFF480000)),
        WorkspaceColorway(R.drawable.avatar_texture_drop_lightblue_blue, Color(0xFF395766)),
        WorkspaceColorway(R.drawable.avatar_texture_drop_blue_navy, Color(0xFFD9ECFF)),
        WorkspaceColorway(R.drawable.avatar_texture_loop_yellow_orange, Color(0xFF675900)),
        WorkspaceColorway(R.drawable.avatar_texture_loop_orange_amber, Color(0xFF6E2F00)),
        WorkspaceColorway(R.drawable.avatar_texture_stripe_lime_green, Color(0xFF465900)),
        WorkspaceColorway(R.drawable.avatar_texture_stripe_teal_pine, Color(0xFFEAFFFE)),
    )

private fun workspaceColorway(id: String): WorkspaceColorway {
    // FNV-1a over UTF-16, matching the Web and iOS clients.
    val hash = id.fold(2_166_136_261u) { hash, char -> (hash xor char.code.toUInt()) * 16_777_619u }
    return workspaceColorways[(hash % workspaceColorways.size.toUInt()).toInt()]
}
