package ai.okou.android.artifacts

import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.ArtifactImageViewerState
import ai.okou.android.state.rememberArtifactMediaMuted
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactMediaSpeed
import ai.okou.android.state.rememberArtifactWebScroll
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.github.panpf.zoomimage.compose.ZoomState
import java.io.File
import kotlin.time.TimeMark
import okhttp3.HttpUrl

sealed interface ViewerMediaSource {
    val preview: ArtifactPreviewState?
        get() = null

    val model: ArtifactCatalogModel?
        get() = null

    val thumbnail: Bitmap?
        get() = null

    data class Local(val file: LocalFileState) : ViewerMediaSource

    data class Artifact(
        override val preview: ArtifactPreviewState?,
        override val model: ArtifactCatalogModel?,
        val localFile: File? = null,
        override val thumbnail: Bitmap? = null,
        val sourceId: String? = preview?.id,
    ) : ViewerMediaSource
}

@Composable
fun ViewerMediaSource.rememberLocalFileState(): LocalFileState? =
    when (this) {
        is ViewerMediaSource.Local -> file
        is ViewerMediaSource.Artifact -> rememberReadableFileState(localFile)
    }

fun ViewerMediaSource.renewMediaAccessAction(): (suspend () -> HttpUrl?)? {
    val id = (this as? ViewerMediaSource.Artifact)?.sourceId ?: preview?.id ?: return null
    val catalog = model ?: return null
    return { catalog.previewStore.renewMediaAccess(id) }
}

suspend fun shareArtifactOriginal(
    context: Context,
    model: ArtifactCatalogModel,
    id: String,
    original: ArtifactSave,
): ArtifactSaveResult =
    shareOriginalFile(context, original.filename, original.contentType) { copy ->
        model.previewStore.prepareOriginalHandoff(id, original, copy, PreviewHandoffKind.Share)
    }

suspend fun openArtifactOriginal(
    context: Context,
    model: ArtifactCatalogModel,
    id: String,
    original: ArtifactSave,
    allowPackageInstall: Boolean = false,
): ArtifactOpenResult =
    openOriginalFile(
        context = context,
        filename = original.filename,
        contentType = original.contentType,
        allowPackageInstall = allowPackageInstall,
    ) { copy ->
        model.previewStore.prepareOriginalHandoff(id, original, copy, PreviewHandoffKind.Open)
    }

@Composable
fun rememberRetainedPreviewReadStart(
    preview: ArtifactPreviewState?,
    waiting: Boolean,
): TimeMark? = rememberRetainedPreviewReadStart(preview?.readStartedAt, waiting)

@Composable
fun ImageViewerPage(
    source: ViewerMediaSource,
    description: String?,
    zoom: ZoomState?,
    viewer: ArtifactImageViewerState?,
    modifier: Modifier,
    animationScale: Float,
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
) {
    val preview = source.preview
    val model = source.model
    val localFileState = source.rememberLocalFileState()
    val remoteOriginal = preview?.content as? ArtifactContent.OriginalImage
    val independentThumbnail =
        remember(model, preview?.info, preview?.access?.url) {
            preview?.let { model?.independentThumbnailUrl(it) }
        }
    val fallbackThumbnailUrl =
        independentThumbnail ?: preview?.info?.thumbnailUrl?.takeIf { preview.access != null }
    ImageViewerPage(
        source =
            MediaImageSource(
                sourceFile = remoteOriginal?.source,
                originalName = preview?.access?.name?.takeIf { it.isNotBlank() },
                originalSize = preview?.access?.sizeBytes,
                svgPreview =
                    preview?.content is ArtifactContent.Image &&
                        preview.access?.let { artifactFileTypeForFilename(it.type, it.name) } ==
                            "image/svg+xml",
                fallbackBitmap = preview?.content?.previewBitmap,
                thumbnail = source.thumbnail,
                localFileState = localFileState,
                isLocalSource = source is ViewerMediaSource.Local,
                hasCatalog = model != null,
                problem = preview?.problem,
                unsupported = preview?.content == ArtifactContent.Unsupported,
                previewOnly = preview?.access?.previewOnly == true,
                readStartedAt = preview?.readStartedAt,
                rememberFallbackThumbnail =
                    if (model != null && fallbackThumbnailUrl != null) {
                        {
                            model.rememberThumbnail(
                                fallbackThumbnailUrl,
                                preview?.info?.item,
                                preview?.access?.version,
                                cacheOnly = independentThumbnail == null,
                            )
                        }
                    } else null,
                onDiscardUnreadable =
                    if (preview != null && model != null) {
                        { file -> model.previewStore.discardUnreadableImage(preview.id, file) }
                    } else null,
                onRetainDecoded =
                    if (preview != null && remoteOriginal != null && model != null) {
                        { decodedBitmap, memoryKey ->
                            model.previewStore.retainDecodedImage(
                                preview.id,
                                remoteOriginal,
                                decodedBitmap,
                                memoryKey,
                            )
                        }
                    } else null,
            ),
        description = description,
        zoom = zoom,
        viewer = viewer,
        modifier = modifier,
        animationScale = animationScale,
        pagingFocus = pagingFocus,
        chrome = chrome,
    )
}

@Composable
fun VideoViewerPage(
    source: ViewerMediaSource,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    paging: Boolean,
    autoPlay: Boolean,
    animationScale: Float = rememberSystemAnimationScale(),
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
    playerOpened: MutableState<Boolean> = rememberArtifactMediaOpened(),
    playbackPosition: MutableLongState = rememberArtifactMediaPosition(),
    playbackSpeed: MutableFloatState = rememberArtifactMediaSpeed(),
    muted: MutableState<Boolean> = rememberArtifactMediaMuted(),
) {
    val preview = source.preview
    val model = source.model
    val localFileState = source.rememberLocalFileState()
    val media = (preview?.content as? ArtifactContent.Media)?.takeIf { it.video }
    val independentThumbnail =
        remember(model, preview?.info, preview?.access?.url, media?.posterUrl) {
            media?.posterUrl ?: preview?.let { model?.independentThumbnailUrl(it) }
        }
    VideoViewerPage(
        source =
            MediaVideoSource(
                stream = media?.stream,
                localFileState = localFileState,
                isLocalSource = source is ViewerMediaSource.Local,
                hasCatalog = model != null,
                thumbnail = source.thumbnail,
                problem = preview?.problem,
                unsupported = preview?.content == ArtifactContent.Unsupported,
                previewOnly = preview?.access?.previewOnly == true,
                isAvatar = preview?.item?.kind == ArtifactKind.Avatar,
                readStartedAt = preview?.readStartedAt,
                onRenewMediaAccess = source.renewMediaAccessAction(),
                rememberFallbackPoster =
                    if (model != null && independentThumbnail != null) {
                        { cacheOnly ->
                            model.rememberThumbnail(
                                independentThumbnail,
                                preview?.info?.item,
                                preview?.access?.version,
                                cacheOnly = cacheOnly,
                            )
                        }
                    } else null,
            ),
        description = description,
        modifier = modifier,
        active = active,
        paging = paging,
        autoPlay = autoPlay,
        animationScale = animationScale,
        pagingFocus = pagingFocus,
        chrome = chrome,
        playerOpened = playerOpened,
        playbackPosition = playbackPosition,
        playbackSpeed = playbackSpeed,
        muted = muted,
    )
}

@Composable
fun AudioArtifactPreview(
    source: ViewerMediaSource,
    active: Boolean,
    playerOpened: MutableState<Boolean>,
    playbackPosition: MutableLongState,
    onPlaybackFailure: () -> Unit,
    paging: Boolean = false,
    playbackSpeed: MutableFloatState = rememberArtifactMediaSpeed(),
    muted: MutableState<Boolean> = rememberArtifactMediaMuted(),
) {
    val content = (source.preview?.content as? ArtifactContent.Media)?.takeIf { !it.video }
    val readableLocal =
        when (source) {
            is ViewerMediaSource.Local -> (source.file as? LocalFileState.Ready)?.file
            is ViewerMediaSource.Artifact -> source.localFile
        }
    AudioArtifactPreview(
        source =
            MediaAudioSource(
                stream = content?.stream,
                localFile = readableLocal,
                onRenewMediaAccess = source.renewMediaAccessAction(),
            ),
        active = active,
        playerOpened = playerOpened,
        playbackPosition = playbackPosition,
        onPlaybackFailure = onPlaybackFailure,
        paging = paging,
        playbackSpeed = playbackSpeed,
        muted = muted,
    )
}

@Composable
fun PresentationViewerPage(
    preview: ArtifactPreviewState?,
    description: String?,
    modifier: Modifier,
    active: Boolean,
    animationScale: Float = rememberSystemAnimationScale(),
    pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
    chrome: ViewerPageChrome = ViewerPageChrome(),
    scrollPosition: MutableIntState = rememberArtifactWebScroll(),
) {
    val content = preview?.content
    PresentationViewerPage(
        source =
            MediaPresentationSource(
                presentation = (content as? ArtifactContent.HostedPresentation)?.presentation,
                problem = preview?.problem,
                unsupported = content == ArtifactContent.Unsupported,
                hasContent = content != null,
                readStartedAt = preview?.readStartedAt,
            ),
        description = description,
        modifier = modifier,
        active = active,
        animationScale = animationScale,
        pagingFocus = pagingFocus,
        chrome = chrome,
        scrollPosition = scrollPosition,
    )
}
