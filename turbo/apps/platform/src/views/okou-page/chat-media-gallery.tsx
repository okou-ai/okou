import type { CSSProperties, KeyboardEvent, ReactNode } from "react";
import { MediaQuoteButton } from "./media-quote-button.tsx";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import {
  Expand,
  ImageOff,
  Loader2,
  Minus,
  PanelRight,
  Play,
  Plus,
  RotateCcw,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button, cn, ScrollArea, ToggleButton } from "@okouai/ui";
import { attachmentThumbnailUrl } from "../../signals/attachment-resource-url.ts";
import type { ArtifactSignals } from "../../signals/chat-page/artifact-card-signals.ts";
import {
  galleryFrameRatio,
  minimumGalleryRatio,
  type ChatMedia,
  type ChatMediaGallery,
  type ChatMediaRow,
} from "../../signals/chat-page/chat-media-gallery.ts";
import {
  INLINE_IMAGE_MAX_ZOOM,
  INLINE_IMAGE_MIN_ZOOM,
  type InlineZoomKeyAction,
} from "../../signals/chat-page/inline-image-zoom.ts";
import { openAttachmentLightbox$ } from "../../signals/okou-page/attachment-chips.ts";
import { openMarkdownArtifact$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import {
  chatInlineImageZoomEnabled$,
  imagePreviewModeEnabled$,
} from "../../signals/external/feature-switch.ts";
import type { ImagePreviewMode } from "../../signals/image-preview-mode.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { shouldUseNativeAnchorNavigation } from "./attachment-preview.tsx";
import { attachmentFilenameFromUrl } from "./attachment-url.ts";

// The strip also supplies a placeholder while an image is still in flight.
const thumbnailSize = { width: 128, height: 2048 } as const;

function frameSize({ ratio, layout }: ChatMedia) {
  if (layout) {
    return { width: layout === "image_list" ? 324 : 640, height: 1024 };
  }
  // A height-limited rendition of a long page can be narrower than the
  // viewport. Request by width, targeting at most 8192 rows for the page.
  if (ratio && ratio < 640 / 2048) {
    return { width: Math.max(1, Math.min(640, Math.floor(8192 * ratio))) };
  }
  return { width: 1080, height: 2160 };
}

function resized(url: string, size: { width: number; height?: number }) {
  return attachmentThumbnailUrl({ url, contentType: undefined }, size);
}

function ThumbnailImage({ src, strip }: { src: string; strip: boolean }) {
  return (
    <img
      src={src}
      alt=""
      loading="lazy"
      className={cn(
        "size-full",
        strip ? "object-cover object-top" : "object-contain object-left",
      )}
    />
  );
}

function ArtifactThumbnail({
  item,
  signals,
  strip,
}: {
  item: ChatMedia;
  signals: ArtifactSignals;
  strip: boolean;
}) {
  const source = useLastResolved(
    item.kind === "video"
      ? signals.previewImageSource$
      : signals.thumbnailSource$,
  );
  return source ? (
    <ThumbnailImage
      src={attachmentThumbnailUrl(source, thumbnailSize)}
      strip={strip}
    />
  ) : null;
}

function Thumbnail({
  item,
  strip = false,
}: {
  item: ChatMedia;
  strip?: boolean;
}) {
  const src = item.kind === "video" ? item.poster : item.url;
  return (
    <>
      {item.card ? (
        <ArtifactThumbnail
          item={item}
          signals={item.card.signals}
          strip={strip}
        />
      ) : src ? (
        <ThumbnailImage src={resized(src, thumbnailSize)} strip={strip} />
      ) : null}
      {item.kind === "video" && (
        <span className="absolute inset-0 grid place-items-center bg-overlay/40 text-on-filled">
          <Play size={16} fill="currentColor" />
        </span>
      )}
    </>
  );
}

function GalleryImage({
  item,
  selection,
  src,
  fullSrc,
  preferFullRes = false,
  placeholder,
  crop,
}: {
  item: ChatMedia;
  selection: ChatMediaRow["selection"];
  src: string;
  fullSrc?: string;
  preferFullRes?: boolean;
  placeholder?: string;
  crop: boolean;
}) {
  const setDisplay = useSet(selection.setDisplay$);
  const fullResReadyUrls = useGet(selection.zoom.fullResReadyUrls$);
  const markFullResReady = useSet(selection.zoom.markFullResReady$);
  const loadFullRes = preferFullRes && Boolean(fullSrc) && fullSrc !== src;
  const fullResReady =
    loadFullRes && fullSrc !== undefined && fullResReadyUrls.has(fullSrc);
  const galleryImageClass = cn(
    "block size-full",
    item.layout === "image_list"
      ? "object-cover"
      : item.layout === "image_grid"
        ? "object-contain"
        : crop
          ? "object-cover object-top"
          : "object-contain object-left",
  );
  return (
    <>
      {placeholder && (
        <img
          src={placeholder}
          alt=""
          aria-hidden="true"
          loading="lazy"
          draggable={false}
          className={galleryImageClass}
        />
      )}
      <img
        src={src}
        alt={item.label}
        loading="lazy"
        draggable={false}
        onLoad={({ currentTarget }) => {
          const { naturalWidth, naturalHeight } = currentTarget;
          setDisplay(item.url, {
            src,
            status: "ready",
            ratio:
              naturalWidth > 0 && naturalHeight > 0
                ? naturalWidth / naturalHeight
                : undefined,
          });
        }}
        onError={() => {
          setDisplay(item.url, { src, status: "failed" });
        }}
        className={cn(
          galleryImageClass,
          placeholder && "absolute inset-0 opacity-0",
        )}
      />
      {loadFullRes && fullSrc !== undefined && (
        <img
          src={fullSrc}
          alt=""
          aria-hidden="true"
          loading="eager"
          decoding="async"
          draggable={false}
          onLoad={() => {
            markFullResReady(fullSrc);
          }}
          className={cn(
            galleryImageClass,
            "pointer-events-none absolute inset-0",
            fullResReady ? "opacity-100" : "opacity-0",
          )}
        />
      )}
    </>
  );
}

function galleryImageInput(item: ChatMedia) {
  return {
    kind: "image" as const,
    url: item.url,
    filename: attachmentFilenameFromUrl(item.url),
    contentType: "image/*",
    threadId: item.threadId,
    sourceEventId: item.eventId,
    shareAvailable: false,
  };
}

// Only the inner link follows the decoded image. A legacy image or an edited
// file can have a different actual size from its reserved slide.
function imageLayout(
  item: ChatMedia,
  display: { ratio?: number } | undefined,
  failed: boolean,
) {
  const ratio = display?.ratio ?? item.ratio;
  if (!ratio || failed) {
    return { crop: false };
  }
  const fit = Math.max(minimumGalleryRatio, ratio);
  return {
    crop: ratio < minimumGalleryRatio,
    style: { maxWidth: `${fit * 100}cqh`, maxHeight: `${100 / fit}cqw` },
  };
}

function GalleryQuoteButton({
  item,
  failed,
  thumbnail,
  src,
}: {
  item: ChatMedia;
  failed: boolean;
  thumbnail?: string;
  src?: string;
}) {
  if (item.kind !== "image" || failed) {
    return null;
  }
  return (
    <MediaQuoteButton
      threadId={item.threadId}
      kind="image"
      label={item.label}
      url={item.url}
      thumbnail={thumbnail ?? src}
      besideExpand={Boolean(src)}
    />
  );
}

function ImagePreviewActions({
  onOpen,
}: {
  onOpen: (mode: ImagePreviewMode) => void;
}) {
  const { t } = useTranslation();
  const buttonClass =
    "pointer-events-auto size-8 rounded-full bg-overlay/50 p-0 text-on-filled hover:bg-overlay/70 hover:text-on-filled";
  return (
    <div className="pointer-events-none absolute top-2 right-2 hidden gap-2 xl:flex [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:opacity-100 group-focus-within/quote:opacity-100">
      <Button
        type="button"
        variant="quiet"
        size="xs"
        className={buttonClass}
        showTooltip
        aria-label={t(($) => {
          return $.artifacts.actions.openInSidebar;
        })}
        onClick={() => {
          onOpen("sidebar");
        }}
      >
        <PanelRight size={16} />
      </Button>
      <Button
        type="button"
        variant="quiet"
        size="xs"
        className={buttonClass}
        showTooltip
        aria-label={t(($) => {
          return $.artifacts.actions.enlargeImage;
        })}
        onClick={() => {
          onOpen("dialog");
        }}
      >
        <Expand size={16} />
      </Button>
    </div>
  );
}

function useOpenMediaPreview(item: ChatMedia) {
  const open = useSet(openMarkdownArtifact$);
  const openImage = useSet(openAttachmentLightbox$);
  const signal = useGet(pageSignal$);
  return (imagePreviewMode?: ImagePreviewMode) => {
    if (item.card) {
      detach(
        open({ ...item.card, imagePreviewMode }, signal),
        Reason.DomCallback,
      );
    } else if (item.kind === "image") {
      detach(
        openImage({ ...galleryImageInput(item), imagePreviewMode }, signal),
        Reason.DomCallback,
      );
    }
  };
}

function InlineImageZoomControls({
  url,
  selection,
}: {
  url: string;
  selection: ChatMediaRow["selection"];
}) {
  const { t } = useTranslation();
  const zoom = useGet(selection.zoom.state$);
  const zoomByStep = useSet(selection.zoom.zoomByStep$);
  const resetZoom = useSet(selection.zoom.reset$);
  const zoomed = zoom.scale > INLINE_IMAGE_MIN_ZOOM;
  const canZoomOut = zoom.scale > INLINE_IMAGE_MIN_ZOOM;
  const canZoomIn = zoom.scale < INLINE_IMAGE_MAX_ZOOM;
  const buttonClass =
    "pointer-events-auto size-6 rounded-full p-0 text-on-filled hover:bg-on-filled/15 hover:text-on-filled disabled:opacity-40";
  return (
    <div
      data-testid="chat-inline-zoom-controls"
      className={cn(
        "pointer-events-none absolute right-2 bottom-2 z-10 flex items-center gap-0.5 rounded-full bg-overlay/55 px-1 py-0.5 text-on-filled backdrop-blur-sm transition-opacity",
        zoomed
          ? "opacity-100"
          : "[@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:opacity-100 group-focus-within/quote:opacity-100",
      )}
    >
      <Button
        type="button"
        variant="quiet"
        size="xs"
        className={buttonClass}
        showTooltip
        disabled={!canZoomOut}
        data-testid="chat-inline-zoom-out"
        aria-label={t(($) => {
          return $.artifacts.actions.zoomOut;
        })}
        onClick={() => {
          zoomByStep(-1);
        }}
      >
        <Minus size={14} />
      </Button>
      <span
        data-testid="chat-inline-zoom-level"
        className="min-w-9 select-none text-center text-xs font-medium tabular-nums"
      >
        {Math.round(zoom.scale * 100)}%
      </span>
      <Button
        type="button"
        variant="quiet"
        size="xs"
        className={buttonClass}
        showTooltip
        disabled={!canZoomIn}
        data-testid="chat-inline-zoom-in"
        aria-label={t(($) => {
          return $.artifacts.actions.zoomIn;
        })}
        onClick={() => {
          zoomByStep(1, url);
        }}
      >
        <Plus size={14} />
      </Button>
      {zoomed && (
        <Button
          type="button"
          variant="quiet"
          size="xs"
          className={buttonClass}
          showTooltip
          data-testid="chat-inline-zoom-reset"
          aria-label={t(($) => {
            return $.artifacts.actions.resetZoom;
          })}
          onClick={() => {
            resetZoom(true);
          }}
        >
          <RotateCcw size={13} />
        </Button>
      )}
    </div>
  );
}

function inlineZoomKeyAction(
  event: KeyboardEvent<HTMLDivElement>,
  zoomed: boolean,
): InlineZoomKeyAction | undefined {
  if (
    event.defaultPrevented ||
    event.altKey ||
    event.ctrlKey ||
    event.metaKey
  ) {
    return undefined;
  }
  if (event.key === "Escape") {
    return zoomed ? "reset" : undefined;
  }
  if (
    !(event.target instanceof HTMLElement) ||
    event.target.dataset.inlineZoomCanvas === undefined
  ) {
    return undefined;
  }
  const actions: Partial<Record<string, InlineZoomKeyAction>> = {
    "+": "zoomIn",
    "=": "zoomIn",
    "-": "zoomOut",
    _: "zoomOut",
    "0": "reset",
    ArrowLeft: "panLeft",
    ArrowRight: "panRight",
    ArrowUp: "panUp",
    ArrowDown: "panDown",
  };
  const action = actions[event.key];
  if (!action) {
    return undefined;
  }
  return action === "zoomIn" || action === "zoomOut" || zoomed
    ? action
    : undefined;
}

function InlineZoomCanvas({
  item,
  label,
  selection,
  children,
}: {
  item: ChatMedia;
  label: string;
  selection: ChatMediaRow["selection"];
  children: ReactNode;
}) {
  const zoom = useGet(selection.zoom.state$);
  const toggleDoubleClickZoom = useSet(selection.zoom.toggleDoubleClick$);
  const startPan = useSet(selection.zoom.startPan$);
  const movePan = useSet(selection.zoom.movePan$);
  const endPan = useSet(selection.zoom.endPan$);
  const zoomed = zoom.scale > INLINE_IMAGE_MIN_ZOOM;
  return (
    <div
      tabIndex={0}
      role="region"
      aria-label={item.label || label}
      data-inline-zoom-canvas=""
      data-testid="chat-inline-zoom-canvas"
      className={cn(
        "size-full outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
        zoomed
          ? zoom.dragging
            ? "cursor-grabbing touch-none select-none"
            : "cursor-grab touch-none select-none"
          : "cursor-zoom-in",
      )}
      onDoubleClick={(event) => {
        const rect = event.currentTarget.getBoundingClientRect();
        event.currentTarget.focus({ preventScroll: true });
        toggleDoubleClickZoom(
          event.clientX - rect.left,
          event.clientY - rect.top,
          item.url,
        );
      }}
      onPointerDown={(event) => {
        if (!zoomed || event.button !== 0) {
          return;
        }
        event.preventDefault();
        event.currentTarget.focus({ preventScroll: true });
        event.currentTarget.setPointerCapture?.(event.pointerId);
        startPan(event.pointerId, event.clientX, event.clientY);
      }}
      onPointerMove={(event) => {
        if (!zoom.dragging) {
          return;
        }
        movePan(event.pointerId, event.clientX, event.clientY);
      }}
      onPointerUp={(event) => {
        if (!zoom.dragging) {
          return;
        }
        if (event.currentTarget.hasPointerCapture?.(event.pointerId)) {
          event.currentTarget.releasePointerCapture(event.pointerId);
        }
        endPan(event.pointerId);
      }}
      onPointerCancel={(event) => {
        if (!zoom.dragging) {
          return;
        }
        endPan(event.pointerId);
      }}
    >
      <div
        data-testid="chat-inline-zoom-transform"
        className={cn(
          "relative size-full origin-center",
          zoom.smooth &&
            "motion-safe:transition-transform motion-safe:duration-150 motion-safe:ease-out",
        )}
        style={
          zoomed || zoom.smooth
            ? {
                transform: `translate3d(${zoom.x}px, ${zoom.y}px, 0) scale(${zoom.scale})`,
              }
            : undefined
        }
      >
        {children}
      </div>
    </div>
  );
}

function InlineZoomableImage({
  item,
  selection,
  style,
  children,
}: {
  item: ChatMedia;
  selection: ChatMediaRow["selection"];
  style?: CSSProperties;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const openPreview = useOpenMediaPreview(item);
  const previewEnabled = useGet(imagePreviewModeEnabled$);
  const zoom = useGet(selection.zoom.state$);
  const zoomSurfaceRef = useSet(selection.zoom.surfaceRef$);
  const handleZoomKey = useSet(selection.zoom.handleKey$);
  const zoomed = zoom.scale > INLINE_IMAGE_MIN_ZOOM;
  const label = t(
    ($) => {
      return $.chat.attachments.previewFile;
    },
    {
      filename: item.label,
    },
  );
  return (
    <div
      ref={zoomSurfaceRef}
      data-media-url={item.url}
      data-testid="chat-inline-zoom-frame"
      data-zoomable-image-canvas="true"
      data-zoom-scale={String(zoom.scale)}
      style={style}
      className="absolute inset-y-0 left-0 my-auto size-full overflow-hidden rounded-[var(--okou-chat-card-radius)]"
      onKeyDown={(event) => {
        const action = inlineZoomKeyAction(event, zoomed);
        if (!action) {
          return;
        }
        event.preventDefault();
        if (event.key === "Escape") {
          event.stopPropagation();
        }
        handleZoomKey(action, item.url);
      }}
    >
      <InlineZoomCanvas item={item} label={label} selection={selection}>
        {children}
      </InlineZoomCanvas>
      <a
        href={item.url}
        target="_blank"
        rel="noopener noreferrer"
        aria-label={label}
        className={cn(
          "absolute top-2 right-2 grid size-8 place-items-center rounded-full bg-overlay/50 text-on-filled transition-colors hover:bg-overlay/70 [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:opacity-100 group-focus-within/quote:opacity-100 focus-visible:opacity-100",
          previewEnabled && "xl:hidden",
        )}
        onClick={(event) => {
          if (shouldUseNativeAnchorNavigation(event)) {
            return;
          }
          event.preventDefault();
          openPreview();
        }}
      >
        <Expand size={16} />
      </a>
      {previewEnabled && <ImagePreviewActions onOpen={openPreview} />}
      <InlineImageZoomControls url={item.url} selection={selection} />
    </div>
  );
}

function MediaPreviewLink({
  item,
  ready,
  style,
  children,
}: {
  item: ChatMedia;
  ready: boolean;
  style?: CSSProperties;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const openPreview = useOpenMediaPreview(item);
  const label = t(
    ($) => {
      return $.chat.attachments.previewFile;
    },
    {
      filename: item.label,
    },
  );
  const previewEnabled = useGet(imagePreviewModeEnabled$);
  const showActions = previewEnabled && item.kind === "image" && ready;
  const link = (
    <a
      href={item.url}
      target="_blank"
      rel="noopener noreferrer"
      aria-label={label}
      className={cn(
        "group/media block",
        item.kind === "video" && ready
          ? "absolute top-2 right-2"
          : "absolute inset-y-0 left-0 my-auto size-full overflow-hidden rounded-[var(--okou-chat-card-radius)]",
      )}
      style={showActions ? undefined : style}
      onClick={(event) => {
        if (shouldUseNativeAnchorNavigation(event)) {
          return;
        }
        if (item.card || item.kind === "image") {
          event.preventDefault();
          openPreview();
        }
      }}
    >
      {children}
      {ready && (
        <span
          className={cn(
            "grid size-8 place-items-center rounded-full bg-overlay/50 text-on-filled transition-colors group-hover/media:bg-overlay/70",
            showActions && "xl:hidden",
            item.kind === "image" &&
              "absolute top-2 right-2 opacity-0 group-hover/media:opacity-100 group-hover/quote:opacity-100 group-focus-visible/media:opacity-100",
          )}
        >
          <Expand size={16} />
        </span>
      )}
    </a>
  );
  return showActions ? (
    <div className="absolute inset-y-0 left-0 my-auto size-full" style={style}>
      {link}
      <ImagePreviewActions onOpen={openPreview} />
    </div>
  ) : (
    link
  );
}

function MediaFallbackState({
  failed,
  label,
}: {
  failed: boolean;
  label: string;
}) {
  const { t } = useTranslation();
  if (failed) {
    return (
      <span className="flex items-center gap-2 p-3 text-sm text-muted-foreground">
        <ImageOff size={18} />{" "}
        {label ||
          t(($) => {
            return $.artifacts.access.title;
          })}
      </span>
    );
  }
  return (
    <span className="grid h-full place-items-center text-muted-foreground">
      <Loader2 className="animate-spin" size={18} />
    </span>
  );
}

function canUseInlineZoom(
  item: ChatMedia,
  flags: { enabled: boolean; active: boolean; ready: boolean },
): boolean {
  return (
    flags.enabled &&
    flags.active &&
    flags.ready &&
    item.kind === "image" &&
    !item.layout
  );
}

function MediaFrame({
  item,
  selection,
  src,
  fullSrc,
  thumbnail,
  poster,
  failed: unavailable,
  active = false,
}: {
  item: ChatMedia;
  selection: ChatMediaRow["selection"];
  src?: string;
  fullSrc?: string;
  thumbnail?: string;
  poster?: string;
  failed?: boolean;
  active?: boolean;
}) {
  const setDisplay = useSet(selection.setDisplay$);
  const last = useGet(selection.displays$).get(item.url);
  const inlineZoomEnabled = useGet(chatInlineImageZoomEnabled$);
  const zoomedUrls = useGet(selection.zoom.zoomedUrls$);
  const display = last?.src === src ? last : undefined;
  const failed = unavailable || display?.status === "failed";
  const { crop, style } = imageLayout(item, display, failed);
  // A new full-size request may take much longer than a swipe. Keep the
  // already requested strip image in flow until the new image has dimensions.
  const placeholder = !display && thumbnail !== src ? thumbnail : undefined;
  const ready = Boolean(src) && !failed;
  const isImage = item.kind === "image";
  const useInlineZoom = canUseInlineZoom(item, {
    enabled: inlineZoomEnabled,
    active,
    ready,
  });
  const imageNode =
    src && isImage ? (
      <GalleryImage
        item={item}
        selection={selection}
        src={src}
        fullSrc={fullSrc}
        preferFullRes={inlineZoomEnabled && zoomedUrls.has(item.url)}
        placeholder={placeholder}
        crop={crop && !item.layout}
      />
    ) : null;
  const previewBody =
    failed || !src ? (
      <MediaFallbackState failed={failed} label={item.label} />
    ) : (
      imageNode
    );
  const videoSrc = !isImage && ready ? src : undefined;
  return (
    <>
      {videoSrc && (
        <video
          src={videoSrc}
          poster={poster}
          aria-label={item.label}
          controls
          playsInline
          preload="metadata"
          onError={() => {
            setDisplay(item.url, { src: videoSrc, status: "failed" });
          }}
          className="block size-full bg-overlay object-contain"
        />
      )}
      {useInlineZoom ? (
        <InlineZoomableImage item={item} selection={selection} style={style}>
          {imageNode}
        </InlineZoomableImage>
      ) : (
        <MediaPreviewLink
          item={item}
          ready={ready}
          style={item.layout ? undefined : style}
        >
          {previewBody}
        </MediaPreviewLink>
      )}
      <GalleryQuoteButton
        item={item}
        failed={failed}
        thumbnail={thumbnail}
        src={src}
      />
    </>
  );
}

function ArtifactFrame({
  item,
  selection,
  signals,
  hasStrip,
  active,
}: {
  item: ChatMedia;
  selection: ChatMediaRow["selection"];
  signals: ArtifactSignals;
  hasStrip: boolean;
  active: boolean;
}) {
  const source = useLoadable(signals.thumbnailSource$);
  const poster = useLastResolved(signals.previewImageUrl$);
  const src =
    source.state === "hasData"
      ? item.kind === "image"
        ? attachmentThumbnailUrl(source.data, frameSize(item))
        : source.data.url
      : undefined;
  const fullSrc =
    source.state === "hasData" && item.kind === "image"
      ? source.data.url
      : undefined;
  return (
    <MediaFrame
      item={item}
      selection={selection}
      src={src}
      fullSrc={fullSrc}
      thumbnail={
        hasStrip && item.kind === "image" && source.state === "hasData"
          ? attachmentThumbnailUrl(source.data, thumbnailSize)
          : undefined
      }
      poster={poster}
      failed={source.state === "hasError"}
      active={active}
    />
  );
}

function GalleryFrame({
  item,
  selection,
  hasStrip,
  active = false,
}: {
  item: ChatMedia;
  selection: ChatMediaRow["selection"];
  hasStrip: boolean;
  active?: boolean;
}) {
  if (item.card) {
    return (
      <ArtifactFrame
        item={item}
        selection={selection}
        signals={item.card.signals}
        hasStrip={hasStrip}
        active={active}
      />
    );
  }
  const image = item.kind === "image";
  return (
    <MediaFrame
      item={item}
      selection={selection}
      src={image ? resized(item.url, frameSize(item)) : item.url}
      fullSrc={image ? item.url : undefined}
      thumbnail={
        image && hasStrip ? resized(item.url, thumbnailSize) : undefined
      }
      poster={item.poster && resized(item.poster, { width: 800, height: 500 })}
      active={active}
    />
  );
}

function GallerySlides({ gallery }: { gallery: ChatMediaRow }) {
  const { items, selection, index } = gallery;
  const previousUrl = useGet(selection.previousUrl$);
  const drag = useGet(selection.drag$);
  const multiple = items.length > 1;
  return (
    <>
      {items.map((media, position) => {
        const active = position === index;
        const direction = Math.sign(position - index);
        const neighbour = drag !== 0 && position === index - Math.sign(drag);
        // Keep the same image mounted through a drag, selection and reversal.
        // Only the active page may mount a video player.
        const adjacent = Math.abs(position - index) === 1;
        const retained = adjacent || previousUrl === media.url;
        // Reveal the incoming slide before its first transform frame. Delaying
        // visibility even one frame leaves a gap on non-adjacent jumps.
        return (
          <div
            key={media.url}
            inert={!active}
            aria-hidden={!active}
            className={cn(
              "group/quote absolute inset-0 [container-type:size]",
              !active && !neighbour && "invisible",
              !drag && "motion-safe:duration-250 motion-safe:ease-out",
              !drag &&
                (active
                  ? "motion-safe:transition-transform"
                  : "motion-safe:transition-[transform,visibility]"),
            )}
            style={{
              transform: `translate3d(calc(${direction * 100}% + ${drag}px),0,0)`,
            }}
          >
            {active || (retained && media.kind === "image") ? (
              <GalleryFrame
                item={media}
                selection={selection}
                hasStrip={multiple}
                active={active}
              />
            ) : retained ? (
              <Thumbnail item={media} />
            ) : null}
          </div>
        );
      })}
    </>
  );
}

function GalleryViewport({ gallery }: { gallery: ChatMediaRow }) {
  const { items, selection, index } = gallery;
  const thumbnails = useGet(selection.thumbnailRatios$);
  const start = useSet(selection.startSwipe$);
  const move = useSet(selection.moveSwipe$);
  const end = useSet(selection.endSwipe$);
  const item = items[index];
  if (!item) {
    return null;
  }
  const multiple = items.length > 1;
  // The widest member determines the common height. Switching slides only
  // changes the width of the image inside it, never the transcript height.
  const ratio = items.reduce((widest, media) => {
    return media.ratio
      ? Math.max(widest, galleryFrameRatio(media.ratio))
      : widest;
  }, 0);
  // Reserve the same landscape cover as native clients for legacy previews.
  // Narrow the whole strip to the widest decoded photo without changing height.
  const coverRatio = 16 / 9;
  const width =
    !ratio && multiple
      ? items.reduce((widest, media) => {
          return Math.max(widest, thumbnails.get(media.url) ?? coverRatio);
        }, minimumGalleryRatio)
      : coverRatio;
  const scale = Math.min(1, width / coverRatio);
  return (
    <div
      className={cn(
        "group/quote relative min-w-0 overflow-hidden rounded-[var(--okou-chat-card-radius)] @[34rem]:flex-1",
        multiple && item.kind === "image" && "touch-pan-y touch-pinch-zoom",
      )}
      style={{
        aspectRatio: ratio || coverRatio * scale,
        width: `${scale * 100}%`,
        flexGrow: scale,
        maxWidth:
          ratio && ratio < 1.01
            ? "25rem"
            : ratio < 2
              ? `${scale * 30}rem`
              : undefined,
      }}
      onTouchStart={(event) => {
        const point = event.touches[0];
        // The native video controls own drag and seek gestures.
        start(
          multiple &&
            item.kind === "image" &&
            event.touches.length === 1 &&
            point
            ? { x: point.clientX, y: point.clientY }
            : null,
        );
      }}
      onTouchMove={(event) => {
        const point = event.touches[0];
        if (event.touches.length !== 1 || !point) {
          start(null);
          return;
        }
        move(
          point.clientX,
          point.clientY,
          gallery,
          event.currentTarget.clientWidth,
        );
      }}
      onTouchCancel={() => {
        return start(null);
      }}
      onTouchEnd={(event) => {
        const point = event.changedTouches[0];
        if (point) {
          const next = end(point.clientX, point.clientY, gallery);
          if (next !== undefined) {
            const strip =
              event.currentTarget.nextElementSibling?.querySelectorAll(
                "button",
              );
            strip?.[next]?.scrollIntoView({
              inline: "nearest",
              block: "nearest",
            });
          }
        }
      }}
    >
      <GallerySlides gallery={gallery} />
    </div>
  );
}

function ImageCollection({ gallery }: { gallery: ChatMediaGallery }) {
  const first = gallery.items[0];
  const list = first?.layout === "image_list";
  const aspectRatio =
    !list &&
    first?.ratio &&
    gallery.items.every((item) => {
      return item.ratio === first.ratio;
    })
      ? Math.min(2, Math.max(0.5, first.ratio))
      : 1;
  return (
    <div data-markdown-ui className="@container my-3">
      <div
        className={cn(
          list ? "divide-y divide-border" : "grid grid-cols-2 gap-2",
          !list && gallery.items.length >= 3 && "@[20rem]:grid-cols-3",
        )}
      >
        {gallery.items.map((item, index) => {
          const frame = (
            <div
              className={cn(
                "group/quote relative min-w-0 overflow-hidden rounded-[var(--okou-chat-card-radius)] bg-muted/40 [container-type:size]",
                list && "w-1/3 max-w-27 shrink-0",
              )}
              style={{ aspectRatio }}
            >
              <GalleryFrame
                item={item}
                selection={gallery.selection}
                hasStrip={false}
              />
            </div>
          );
          return list ? (
            <div
              key={JSON.stringify([item.url, index])}
              className="flex items-start gap-3 py-4 first:pt-0 last:pb-0"
            >
              {frame}
              <div className="min-w-0 wrap-anywhere">
                <strong className="block">{item.label}</strong>
                <div className="mt-1">{item.caption}</div>
              </div>
            </div>
          ) : (
            <div key={item.url}>{frame}</div>
          );
        })}
      </div>
    </div>
  );
}

export function ChatMediaGalleryView({
  gallery,
}: {
  gallery: ChatMediaGallery;
}) {
  const { items, selection } = gallery;
  const selected = useGet(selection.selectedUrl$);
  const index = Math.max(
    0,
    items.findIndex((item) => {
      return item.url === selected;
    }),
  );
  const row = { ...gallery, index };
  const select = useSet(selection.select$);
  const measureThumbnail = useSet(selection.measureThumbnail$);
  if (items[0]?.layout) {
    return <ImageCollection gallery={gallery} />;
  }
  return (
    <div data-markdown-ui className="@container my-3">
      <div className="flex flex-col gap-2 @[34rem]:flex-row @[34rem]:gap-3">
        <GalleryViewport gallery={row} />
        {items.length > 1 && (
          <ScrollArea.Root className="min-w-0 @[34rem]:w-15">
            <ScrollArea.Viewport
              focusable={false}
              className="overscroll-contain motion-safe:scroll-smooth @[34rem]:absolute @[34rem]:inset-0"
            >
              <ScrollArea.Content className="flex gap-2 p-1 @[34rem]:flex-col">
                {items.map((media, position) => {
                  return (
                    <ToggleButton
                      key={media.url}
                      aria-label={`${position + 1} / ${items.length} · ${media.label}`}
                      selected={index === position}
                      onLoadCapture={({ target }) => {
                        if (
                          media.kind === "image" &&
                          !media.ratio &&
                          target instanceof HTMLImageElement &&
                          target.naturalWidth &&
                          target.naturalHeight
                        ) {
                          measureThumbnail(
                            media.url,
                            target.naturalWidth / target.naturalHeight,
                          );
                        }
                      }}
                      onClick={(event) => {
                        select(row, position);
                        event.currentTarget.scrollIntoView({
                          block: "nearest",
                          inline: "nearest",
                        });
                      }}
                      onKeyDown={(event) => {
                        if (
                          event.defaultPrevented ||
                          event.altKey ||
                          event.ctrlKey ||
                          event.metaKey ||
                          event.shiftKey
                        ) {
                          return;
                        }
                        const delta = {
                          ArrowRight: 1,
                          ArrowLeft: -1,
                          ArrowUp: -1,
                          ArrowDown: 1,
                        }[event.key];
                        if (!delta) {
                          return;
                        }
                        const next =
                          event.currentTarget.parentElement?.children[
                            position + delta
                          ];
                        if (next instanceof HTMLButtonElement) {
                          event.preventDefault();
                          next.focus();
                          select(row, position + delta);
                        }
                      }}
                      className={cn(
                        "relative size-12 shrink-0 overflow-hidden border-(length:--border-width-emphasis) bg-muted p-0 hover:opacity-90 @[34rem]:size-13",
                        index === position
                          ? "border-primary dark:border-primary"
                          : "border-transparent",
                      )}
                    >
                      <Thumbnail item={media} strip />
                    </ToggleButton>
                  );
                })}
              </ScrollArea.Content>
            </ScrollArea.Viewport>
          </ScrollArea.Root>
        )}
      </div>
    </div>
  );
}
