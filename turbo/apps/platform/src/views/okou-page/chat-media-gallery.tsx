import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { Expand, ImageOff, Loader2, Play } from "lucide-react";
import { useTranslation } from "react-i18next";
import { cn } from "@okouai/ui";
import { attachmentThumbnailUrl } from "../../signals/attachment-resource-url.ts";
import type { ArtifactSignals } from "../../signals/chat-page/artifact-card-signals.ts";
import type {
  ChatMedia,
  ChatMediaGallery,
} from "../../signals/chat-page/chat-media-gallery.ts";
import { openMarkdownArtifact$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { shouldUseNativeAnchorNavigation } from "./attachment-preview.tsx";
import { ChatCard } from "./components/chat-card.tsx";

const thumbnailSize = { width: 128, height: 128 } as const;

function VideoPoster({ signals }: { signals: ArtifactSignals }) {
  const poster = useLastResolved(signals.previewImageUrl$);
  return poster ? (
    <img
      src={poster}
      alt=""
      loading="lazy"
      className="size-full object-cover"
    />
  ) : null;
}

function Thumbnail({ item }: { item: ChatMedia }) {
  if (item.kind === "video") {
    return (
      <>
        {item.card ? (
          <VideoPoster signals={item.card.signals} />
        ) : (
          item.poster && (
            <img
              src={item.poster}
              alt=""
              loading="lazy"
              className="size-full object-cover"
            />
          )
        )}
        <span className="absolute inset-0 grid place-items-center bg-black/40 text-white">
          <Play size={16} fill="currentColor" />
        </span>
      </>
    );
  }
  return item.card ? (
    <ArtifactThumbnail signals={item.card.signals} />
  ) : (
    <img
      src={item.url}
      alt=""
      loading="lazy"
      className="size-full object-cover object-top"
    />
  );
}

function ArtifactThumbnail({ signals }: { signals: ArtifactSignals }) {
  const source = useLastResolved(signals.thumbnailSource$);
  return source ? (
    <img
      src={attachmentThumbnailUrl(source, thumbnailSize)}
      alt=""
      loading="lazy"
      className="size-full object-cover object-top"
    />
  ) : null;
}

const galleryImageClass =
  "block h-auto max-h-[180cqw] w-full object-cover object-top [aspect-ratio:auto_16/9]";

function GalleryImage({
  item,
  selection,
  src,
  placeholder,
}: {
  item: ChatMedia;
  selection: ChatMediaGallery["selection"];
  src: string;
  placeholder?: string;
}) {
  const measured = useSet(selection.measured$);
  return (
    <>
      {placeholder && (
        <img
          src={placeholder}
          alt=""
          aria-hidden="true"
          loading="lazy"
          draggable={false}
          className={cn(galleryImageClass, "bg-muted")}
        />
      )}
      <img
        src={src}
        alt={item.label}
        loading="lazy"
        draggable={false}
        onLoad={({ currentTarget }) => {
          measured(
            item.url,
            currentTarget.naturalWidth,
            currentTarget.naturalHeight,
          );
        }}
        onError={() => {
          measured(item.url, 0, 0);
        }}
        className={cn(
          galleryImageClass,
          placeholder && "absolute inset-0 opacity-0",
        )}
      />
    </>
  );
}

function MediaFrame({
  item,
  selection,
  src,
  thumbnail,
  poster,
  failed: unavailable,
}: {
  item: ChatMedia;
  selection: ChatMediaGallery["selection"];
  src?: string;
  thumbnail?: string;
  poster?: string;
  failed?: boolean;
}) {
  const { t } = useTranslation();
  const measured = useSet(selection.measured$);
  const display = useGet(selection.display$);
  const failed =
    unavailable || (display?.url === item.url && display.format === "error");
  // A new full-size request may take much longer than a swipe. Keep the
  // already requested strip image in flow until the new image has dimensions.
  const placeholder =
    display?.url !== item.url && thumbnail !== src ? thumbnail : undefined;
  const open = useSet(openMarkdownArtifact$);
  const signal = useGet(pageSignal$);
  const label = t(
    ($) => {
      return $.chat.attachments.previewFile;
    },
    {
      filename: item.label,
    },
  );
  const link = (
    <a
      href={item.url}
      target="_blank"
      rel="noopener noreferrer"
      aria-label={label}
      className={cn(
        "group/media block",
        item.kind === "video" && src && !failed && "absolute top-2 right-2",
      )}
      onClick={(event) => {
        if (item.card && !shouldUseNativeAnchorNavigation(event)) {
          event.preventDefault();
          detach(open(item.card, signal), Reason.DomCallback);
        }
      }}
    >
      {failed ? (
        <span className="flex items-center gap-2 p-3 text-sm text-muted-foreground">
          <ImageOff size={18} />{" "}
          {item.label ||
            t(($) => {
              return $.artifacts.access.title;
            })}
        </span>
      ) : !src ? (
        <span className="grid h-32 place-items-center text-muted-foreground">
          <Loader2 className="animate-spin" size={18} />
        </span>
      ) : (
        <>
          {item.kind === "image" && (
            <GalleryImage
              item={item}
              selection={selection}
              src={src}
              placeholder={placeholder}
            />
          )}
          <span
            className={cn(
              "grid size-8 place-items-center rounded-full bg-black/50 text-white transition-colors group-hover/media:bg-black/70",
              item.kind === "image" &&
                "absolute top-2 right-2 opacity-0 group-hover/media:opacity-100 group-focus-visible/media:opacity-100",
            )}
          >
            <Expand size={16} />
          </span>
        </>
      )}
    </a>
  );
  return (
    <ChatCard className="@container relative overflow-hidden">
      {item.kind === "video" && src && !failed && (
        <video
          src={src}
          poster={poster}
          aria-label={item.label}
          controls
          playsInline
          preload="metadata"
          onLoadedMetadata={({ currentTarget }) => {
            measured(
              item.url,
              currentTarget.videoWidth,
              currentTarget.videoHeight,
            );
          }}
          onError={() => {
            measured(item.url, 0, 0);
          }}
          className="block h-auto w-full bg-black"
        />
      )}
      {link}
    </ChatCard>
  );
}

function ArtifactFrame({
  item,
  selection,
  signals,
  hasStrip,
}: {
  item: ChatMedia;
  selection: ChatMediaGallery["selection"];
  signals: ArtifactSignals;
  hasStrip: boolean;
}) {
  const source = useLoadable(signals.thumbnailSource$);
  const poster = useLastResolved(signals.previewImageUrl$);
  const src =
    source.state === "hasData"
      ? item.kind === "image"
        ? attachmentThumbnailUrl(source.data, { width: 1080, height: 2160 })
        : source.data.url
      : undefined;
  return (
    <MediaFrame
      item={item}
      selection={selection}
      src={src}
      thumbnail={
        hasStrip && item.kind === "image" && source.state === "hasData"
          ? attachmentThumbnailUrl(source.data, thumbnailSize)
          : undefined
      }
      poster={poster}
      failed={source.state === "hasError"}
    />
  );
}

export function ChatMediaGalleryView({
  gallery,
}: {
  gallery: ChatMediaGallery;
}) {
  const { items, selection } = gallery;
  const index = Math.min(useGet(selection.selected$), items.length - 1);
  const select = useSet(selection.select$);
  const display = useGet(selection.display$);
  const start = useSet(selection.startSwipe$);
  const end = useSet(selection.endSwipe$);
  const item = items[index];
  if (!item) {
    return null;
  }
  return (
    <div data-markdown-ui className="@container my-3">
      <div className="flex max-w-[34.5rem] flex-col gap-2 @[34rem]:flex-row @[34rem]:gap-3">
        <div
          className={cn(
            "min-w-0 @[34rem]:flex-1",
            display?.format === "portrait"
              ? "@[34rem]:max-w-[clamp(20rem,44svh,30rem)]"
              : "@[34rem]:max-w-[30rem]",
          )}
          onTouchStart={(event) => {
            const point = event.touches[0];
            start(
              items.length > 1 &&
                item.kind === "image" &&
                event.touches.length === 1 &&
                point
                ? { x: point.clientX, y: point.clientY }
                : null,
            );
          }}
          onTouchEnd={(event) => {
            const point = event.changedTouches[0];
            if (point) {
              const next = end(point.clientX, point.clientY, items.length);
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
          {item.card ? (
            <ArtifactFrame
              key={item.url}
              selection={selection}
              item={item}
              signals={item.card.signals}
              hasStrip={items.length > 1}
            />
          ) : (
            <MediaFrame
              key={item.url}
              selection={selection}
              item={item}
              src={item.url}
              poster={item.poster}
            />
          )}
        </div>
        {items.length > 1 && (
          <div className="relative min-w-0 @[34rem]:w-15">
            <div className="flex gap-2 overflow-auto overscroll-contain p-1 [scrollbar-width:none] @[34rem]:absolute @[34rem]:inset-0 @[34rem]:flex-col">
              {items.map((media, position) => {
                return (
                  <button
                    type="button"
                    key={media.url}
                    title={media.label}
                    aria-label={`${position + 1} / ${items.length} · ${media.label}`}
                    aria-pressed={index === position}
                    onClick={(event) => {
                      select(position);
                      event.currentTarget.scrollIntoView({
                        block: "nearest",
                        inline: "nearest",
                      });
                    }}
                    onKeyDown={(event) => {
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
                        select(position + delta);
                      }
                    }}
                    className="relative size-12 shrink-0 overflow-hidden rounded-lg bg-muted ring-offset-2 ring-offset-background hover:opacity-90 focus-visible:outline-2 focus-visible:outline-ring aria-pressed:ring-2 aria-pressed:ring-link @[34rem]:size-13"
                  >
                    <Thumbnail item={media} />
                  </button>
                );
              })}
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
