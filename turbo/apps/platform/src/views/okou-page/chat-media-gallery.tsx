import { useDesktopFileMenu } from "./desktop-menu.ts";
import type { CSSProperties, PointerEvent, ReactNode } from "react";
import { useMediaLink } from "./media-link.tsx";
import { TooltipHint } from "@okouai/ui/components/ui/tooltip";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import {
  Eye,
  ExternalLink,
  ImageOff,
  Loader2,
  PanelRightOpen,
  Play,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  ButtonGroup,
  cn,
  ScrollArea,
  Skeleton,
  ToggleButton,
} from "@okouai/ui";
import { attachmentThumbnailUrl } from "../../signals/attachment-resource-url.ts";
import type { ArtifactSignals } from "../../signals/chat-page/artifact-card-signals.ts";
import {
  galleryFrameRatio,
  minimumGalleryRatio,
  type ChatMedia,
  type ChatMediaGallery,
  type ChatMediaRow,
} from "../../signals/chat-page/chat-media-gallery.ts";
import { openMessageAttachment$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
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
        strip ? "object-cover object-top" : "object-contain",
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
  loaded,
  placeholder,
  crop,
  mixed,
}: {
  item: ChatMedia;
  selection: ChatMediaRow["selection"];
  src: string;
  loaded: boolean;
  placeholder?: string;
  crop: boolean;
  mixed: boolean;
}) {
  const setDisplay = useSet(selection.setDisplay$);
  const galleryImageClass = cn(
    "block size-full",
    item.layout === "image_list"
      ? "object-cover"
      : item.layout === "image_grid" || mixed
        ? "object-contain"
        : crop
          ? "object-cover object-top"
          : "object-contain object-left",
    mixed && "bg-muted",
  );
  return (
    <>
      {!loaded && placeholder && (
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
          !loaded && "opacity-0",
          !loaded && placeholder && "absolute inset-0",
          !placeholder &&
            "relative motion-safe:transition-opacity motion-safe:duration-300 motion-safe:ease-out",
        )}
      />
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
    eventId: item.eventId,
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

function MediaActions({
  label,
  children,
}: {
  label: string;
  children: ReactNode;
}) {
  return (
    <div className="pointer-events-none absolute inset-x-2 top-2">
      <ButtonGroup
        aria-label={label}
        className="ml-auto max-w-full gap-px [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/quote:opacity-100 group-focus-within/quote:opacity-100"
      >
        {children}
      </ButtonGroup>
    </div>
  );
}

function ImagePreviewAction({ onOpen }: { onOpen: () => void }) {
  const { t } = useTranslation();
  return (
    <>
      {/* The preview indicator passes clicks through to the image link,
          including modified clicks that open the original in another tab. */}
      <span
        aria-hidden="true"
        className="grid size-8 shrink-0 place-items-center bg-overlay/50 text-on-filled group-hover/quote:bg-overlay/70 xl:hidden"
      >
        <Eye size={16} />
      </span>
      <Button
        type="button"
        variant="quiet"
        size="icon-sm"
        className="pointer-events-auto hidden bg-overlay/50 text-on-filled hover:bg-overlay/70 hover:text-on-filled xl:inline-flex"
        showTooltip
        aria-label={t(($) => {
          return $.artifacts.actions.viewImage;
        })}
        onClick={onOpen}
      >
        <Eye />
      </Button>
    </>
  );
}

function useGalleryPreview() {
  const open = useSet(openMessageAttachment$);
  const signal = useGet(pageSignal$);
  const menu = useDesktopFileMenu();
  const preview = async (
    item: ChatMedia,
    imagePreviewMode?: "sidebar",
    player?: HTMLVideoElement | null,
  ) => {
    if (item.card) {
      await open({ ...item.card, imagePreviewMode, player }, signal);
    } else if (item.kind === "image") {
      await open({ ...galleryImageInput(item), imagePreviewMode }, signal);
    }
  };
  return {
    preview,
    contextMenu(event: React.MouseEvent, item: ChatMedia) {
      menu(event, {
        url: item.url,
        filename:
          item.card?.signals.filename ?? attachmentFilenameFromUrl(item.url),
        threadId: item.threadId,
        label: item.label,
        image: item.kind === "image",
        preview: (mode) => {
          return preview(item, mode);
        },
        shareAvailable: !!item.card,
      });
    },
  };
}

function MediaPreviewLink({
  item,
  ready,
  style,
  media,
  children,
}: {
  item: ChatMedia;
  ready: boolean;
  style?: CSSProperties;
  media: ReturnType<typeof useMediaLink>;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const { preview, contextMenu } = useGalleryPreview();
  const label = t(
    ($) => {
      return $.chat.attachments.previewFile;
    },
    {
      filename: item.label,
    },
  );
  const video = item.kind === "video" && ready;
  const panel = video && media && item.card;
  const VideoIcon = item.card ? (panel ? PanelRightOpen : Play) : ExternalLink;
  const action = panel
    ? t(($) => {
        return $.chat.sidebar.openInSidePanel;
      })
    : label;
  const openPreview = (player?: HTMLVideoElement | null) => {
    detach(preview(item, undefined, player), Reason.DomCallback);
  };
  const link = (
    <a
      onContextMenu={(event) => {
        if (ready) {
          contextMenu(event, item);
        }
      }}
      href={item.url}
      target="_blank"
      rel="noopener noreferrer"
      {...media?.dragProps}
      aria-label={action}
      className={
        video
          ? cn(
              "grid size-8 place-items-center bg-overlay/50 text-on-filled hover:bg-overlay/70",
              media
                ? "pointer-events-auto shrink-0"
                : "absolute top-2 right-2 rounded-full transition-colors",
            )
          : "absolute inset-y-0 left-0 my-auto block size-full overflow-hidden rounded-[var(--okou-chat-card-radius)]"
      }
      style={ready ? undefined : style}
      onClick={(event) => {
        if (shouldUseNativeAnchorNavigation(event)) {
          return;
        }
        if (item.card || item.kind === "image") {
          event.preventDefault();
          // Only the selected gallery page mounts a player. Read it here so
          // seeking and playback never cause React renders.
          openPreview(
            panel
              ? event.currentTarget
                  .closest("[data-markdown-ui]")
                  ?.querySelector("video")
              : undefined,
          );
        }
      }}
    >
      {children}
      {video && <VideoIcon size={16} />}
    </a>
  );
  if (!ready) {
    return link;
  }
  if (video) {
    if (!media) {
      return link;
    }
    return (
      <MediaActions label={label}>
        {media.button}
        <TooltipHint render={link}>{action}</TooltipHint>
      </MediaActions>
    );
  }
  return (
    <div className="absolute inset-y-0 left-0 my-auto size-full" style={style}>
      {link}
      <MediaActions label={item.label}>
        {media?.button}
        <ImagePreviewAction
          onOpen={() => {
            openPreview();
          }}
        />
      </MediaActions>
    </div>
  );
}

interface GalleryViewRow extends ChatMediaRow {
  readonly strip?: ChatMedia["kind"] | "mixed";
}

interface GalleryFrameProps {
  readonly item: ChatMedia;
  readonly selection: ChatMediaRow["selection"];
  readonly strip?: GalleryViewRow["strip"];
}

interface MediaFrameProps extends GalleryFrameProps {
  src?: string;
  thumbnail?: string;
  poster?: string;
  failed?: boolean;
}

function useMediaFrame({
  item,
  selection,
  src,
  thumbnail,
  poster,
  failed: unavailable,
}: MediaFrameProps) {
  const last = useGet(selection.displays$).get(item.url);
  const display = last?.src === src ? last : undefined;
  const loaded = display?.status === "ready";
  const failed = unavailable || display?.status === "failed";
  const ready = !!src && !failed;
  const media = useMediaLink(
    ready
      ? {
          kind: item.kind,
          url: item.url,
          label: item.label,
          thumbnail: item.kind === "image" ? (thumbnail ?? src) : poster,
        }
      : undefined,
    true,
  );
  return {
    loaded,
    failed,
    ready,
    videoSrc: item.kind === "video" && ready ? src : undefined,
    media,
    ...imageLayout(item, display, failed),
  };
}

// The browser consumes pointer presses on its own media controls. A permanently
// draggable video would start a file drag halfway through scrubbing the timeline.
// Enable a drag only for a mouse press delivered to the video surface itself.
function videoDragProps(media: ReturnType<typeof useMediaLink>) {
  if (!media) {
    return;
  }
  const release = (event: PointerEvent<HTMLVideoElement>) => {
    event.currentTarget.draggable = false;
  };
  return {
    ...media.dragProps,
    draggable: false,
    onPointerDown(event: PointerEvent<HTMLVideoElement>) {
      event.currentTarget.draggable =
        event.pointerType === "mouse" && event.button === 0;
    },
    onPointerUp: release,
    onPointerLeave: release,
    onPointerCancel: release,
  };
}

function MediaFrame(props: MediaFrameProps) {
  const { item, selection, strip, src, thumbnail, poster } = props;
  const { t } = useTranslation();
  const setDisplay = useSet(selection.setDisplay$);
  const { loaded, failed, ready, videoSrc, media, crop, style } =
    useMediaFrame(props);
  // Even if the poster is missing or the aspect ratios differ, keep the
  // image link and its actions in the same frame as the video player.
  const mixed = strip === "mixed";
  // A new full-size request may take much longer than a swipe. Keep the
  // already requested strip image in flow until the new image has dimensions.
  const placeholder = thumbnail !== src ? thumbnail : undefined;
  return (
    <>
      {videoSrc && (
        <video
          {...videoDragProps(media)}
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
      <MediaPreviewLink
        item={item}
        ready={ready}
        media={media}
        style={item.layout || mixed ? undefined : style}
      >
        {failed ? (
          <span className="flex items-center gap-2 p-3 text-sm text-muted-foreground">
            <ImageOff size={18} />{" "}
            {item.label ||
              t(($) => {
                return $.artifacts.access.title;
              })}
          </span>
        ) : item.kind === "image" ? (
          <>
            {/* Defer display: none until the fade ends so the canvas never flashes through. */}
            {!placeholder && (
              <Skeleton
                aria-hidden="true"
                hidden={loaded}
                data-testid="gallery-image-loading"
                className={cn(
                  "pointer-events-none absolute inset-0 rounded-[inherit] motion-safe:[animation-duration:3.2s]",
                  loaded &&
                    "bg-transparent motion-safe:transition-[background-color,display] motion-safe:transition-discrete motion-safe:duration-300 motion-safe:ease-out",
                )}
              />
            )}
            {src && (
              <GalleryImage
                item={item}
                selection={selection}
                src={src}
                loaded={loaded}
                placeholder={placeholder}
                crop={crop && !item.layout}
                mixed={mixed}
              />
            )}
          </>
        ) : !src ? (
          <span className="grid h-full place-items-center text-muted-foreground">
            <Loader2 className="animate-spin" size={18} />
          </span>
        ) : null}
      </MediaPreviewLink>
    </>
  );
}

function ArtifactFrame({
  signals,
  ...frame
}: GalleryFrameProps & {
  signals: ArtifactSignals;
}) {
  const { item, strip } = frame;
  const source = useLoadable(signals.thumbnailSource$);
  const poster = useLastResolved(signals.previewImageUrl$);
  const src =
    source.state === "hasData"
      ? item.kind === "image"
        ? attachmentThumbnailUrl(source.data, frameSize(item))
        : source.data.url
      : undefined;
  return (
    <MediaFrame
      {...frame}
      src={src}
      thumbnail={
        strip && item.kind === "image" && source.state === "hasData"
          ? attachmentThumbnailUrl(source.data, thumbnailSize)
          : undefined
      }
      poster={poster}
      failed={source.state === "hasError"}
    />
  );
}

function GalleryFrame(frame: GalleryFrameProps) {
  const { item, strip } = frame;
  if (item.card) {
    return <ArtifactFrame {...frame} signals={item.card.signals} />;
  }
  const image = item.kind === "image";
  return (
    <MediaFrame
      {...frame}
      src={image ? resized(item.url, frameSize(item)) : item.url}
      thumbnail={image && strip ? resized(item.url, thumbnailSize) : undefined}
      poster={item.poster && resized(item.poster, { width: 800, height: 500 })}
    />
  );
}

function GallerySlides({ gallery }: { gallery: GalleryViewRow }) {
  const { items, selection, index } = gallery;
  const previousUrl = useGet(selection.previousUrl$);
  const drag = useGet(selection.drag$);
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
                strip={gallery.strip}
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

function GalleryViewport({ gallery }: { gallery: GalleryViewRow }) {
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
  // Measure all posters as they arrive, even before a streaming reply adds
  // its first photo. A video-only strip keeps its original player width.
  const coverRatio = 16 / 9;
  const width =
    !ratio && multiple && gallery.strip !== "video"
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

function ImageCollection({
  gallery,
  children,
}: {
  gallery: ChatMediaGallery;
  children?: ReactNode;
}) {
  const first = gallery.items[0];
  const list = first?.layout === "image_list";
  const childList = Array.isArray(children)
    ? children
    : children
      ? [children]
      : [];
  const aspectRatio =
    !list &&
    first?.ratio &&
    gallery.items.every((item) => {
      return item.ratio === first.ratio;
    })
      ? Math.min(2, Math.max(0.5, first.ratio))
      : 1;
  return (
    <div data-markdown-ui={list ? undefined : ""} className="@container my-3">
      <div
        className={cn(
          list ? "divide-y divide-border" : "grid grid-cols-2 gap-2",
          !list && gallery.items.length >= 3 && "@[20rem]:grid-cols-3",
        )}
      >
        {gallery.items.map((item, index) => {
          const frame = (
            <div
              data-markdown-ui={list ? "" : undefined}
              className={cn(
                "group/quote relative min-w-0 overflow-hidden rounded-[var(--okou-chat-card-radius)] bg-muted/40 [container-type:size]",
                list && "w-1/3 max-w-27 shrink-0",
              )}
              style={{ aspectRatio }}
            >
              <GalleryFrame item={item} selection={gallery.selection} />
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
                {childList[index * 2 + 1]}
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
  children,
}: {
  gallery: ChatMediaGallery;
  children?: ReactNode;
}) {
  const { items, selection } = gallery;
  const selected = useGet(selection.selectedUrl$);
  const index = Math.max(
    0,
    items.findIndex((item) => {
      return item.url === selected;
    }),
  );
  const firstKind = items[0]?.kind;
  const mixed = items.some((media) => {
    return media.kind !== firstKind;
  });
  const row: GalleryViewRow = {
    ...gallery,
    index,
    strip: mixed ? "mixed" : items.length > 1 ? firstKind : undefined,
  };
  const select = useSet(selection.select$);
  const measureThumbnail = useSet(selection.measureThumbnail$);
  const { contextMenu } = useGalleryPreview();
  if (items[0]?.layout) {
    return <ImageCollection gallery={gallery}>{children}</ImageCollection>;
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
                      onContextMenu={(event) => {
                        contextMenu(event, media);
                      }}
                      aria-label={`${position + 1} / ${items.length} · ${media.label}`}
                      selected={index === position}
                      onLoadCapture={({ target }) => {
                        if (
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
