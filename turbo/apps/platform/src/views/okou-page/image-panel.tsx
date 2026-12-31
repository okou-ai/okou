import { artifactTitles$ } from "../../signals/artifacts-page/owned-artifacts.ts";
import { artifactDisplayTitle } from "./artifact-display.ts";
import { useDesktopFileMenu } from "./desktop-menu.ts";
import { useClosePanel } from "./use-panel-actions.ts";
import {
  Panel,
  PanelBody,
  cn,
  ScrollArea,
  ScrollBar,
  ToggleButton,
} from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  imageFullscreen$,
  imageGallery$,
  imagePanelCanvas,
  navigateGallery$,
  readImageOwner$,
  selectGalleryEntry,
  toggleImageFullscreen$,
  type ImageGallery,
  type ImageGalleryThumbnails,
  type ImageLocation,
} from "../../signals/chat-page/image-panel.ts";
import { closeWorkspacePanel$ } from "../../signals/chat-page/panel-coordinator.ts";
import { emptyPreviewItem$ } from "../../signals/chat-page/chat-artifact-preview.ts";
import {
  PendingArtifactPanel,
  ArtifactSidebarContent,
} from "./artifact-sidebar.tsx";
import { SCROLL_FADE_X_WHEN_OVERFLOWING } from "./scroll-fade.ts";
import { ThreadPanelHeader } from "./workspace-panel-header.tsx";

export function ImagePanel({ location }: { readonly location: ImageLocation }) {
  const { t } = useTranslation();
  const close = useClosePanel(closeWorkspacePanel$);
  const toggle = useSet(toggleImageFullscreen$);
  const move = useSet(navigateGallery$);
  const fullscreen = useGet(imageFullscreen$);
  const gallery = useLoadable(imageGallery$);
  const loading =
    gallery.state === "loading" ||
    (gallery.state === "hasData" && gallery.data === null);
  const { current, imageThumbnails, imageNavigation } = galleryPreview(
    gallery.state === "hasData" ? gallery.data : null,
    location.imageId,
    location.threadId,
    (entry) => {
      move(entry.id);
    },
  );
  const detail = useLoadable(current?.artifactReads.item$ ?? emptyPreviewItem$);
  if (!current && loading) {
    return (
      <PendingArtifactPanel
        attachmentId={location.imageId}
        onClose={close}
        fullscreenState={{ active: fullscreen, toggle }}
      >
        <PanelBody scrollable={false} />
      </PendingArtifactPanel>
    );
  }
  if (!current) {
    return (
      <Panel aria-busy={false}>
        <ThreadPanelHeader
          title={t(($) => {
            return $.artifacts.sidebar.singularTitle;
          })}
          onClose={close}
        />
        <PanelBody scrollable={false} className="flex">
          <p className="m-auto text-sm text-muted-foreground">
            {t(($) => {
              return $.artifacts.sidebar.unavailable;
            })}
          </p>
        </PanelBody>
      </Panel>
    );
  }
  return (
    <ArtifactSidebarContent
      artifactRef={current}
      threadId={location.threadId}
      item={detail.state === "hasData" ? detail.data : undefined}
      readOwner$={readImageOwner$}
      imageCanvasSignals={imagePanelCanvas}
      imageThumbnails={imageThumbnails}
      imageNavigation={imageNavigation}
      fullscreenState={{ active: fullscreen, toggle }}
      onClose={close}
    />
  );
}

export function galleryPreview(
  images: ImageGallery | null,
  imageId: string,
  threadId: string,
  move: (entry: ImageGallery[number]) => void,
) {
  const { current, thumbnails, previous, next } = selectGalleryEntry(
    images,
    imageId,
  );
  return {
    current,
    imageThumbnails: thumbnails && (
      <ImageThumbnails {...thumbnails} threadId={threadId} move={move} />
    ),
    imageNavigation: {
      keyboardOnly: true,
      onPrevious: previous
        ? () => {
            move(previous);
          }
        : undefined,
      onNext: next
        ? () => {
            move(next);
          }
        : undefined,
    },
  };
}

function ThumbnailImage({
  image,
  position,
  total,
}: {
  image: ImageGallery[number];
  position: number;
  total: number;
}) {
  const token = useLoadable(image.ref.presignedToken$);
  const title = artifactDisplayTitle(
    useGet(artifactTitles$),
    image.ref,
    token.state === "hasData" && token.data
      ? {
          artifactId: token.data.artifactId,
          title: token.data.title,
          filename: image.ref.url.endsWith("/" + image.ref.filename)
            ? token.data.filename
            : undefined,
        }
      : undefined,
  );
  return (
    <>
      <span className="sr-only">
        {position} / {total} · {title}
      </span>
      <ThumbnailPicture image={image} title={title} />
    </>
  );
}
function ThumbnailPicture({
  image,
  title,
}: {
  image: ImageGallery[number];
  title: string;
}) {
  const source = useLoadable(image.ref.thumbnailUrl$);
  return source.state === "hasData" ? (
    <img
      src={source.data}
      loading="lazy"
      alt=""
      className="size-full object-cover"
    />
  ) : source.state === "hasError" ? (
    <span
      aria-hidden="true"
      className="truncate px-1 text-xs text-muted-foreground"
    >
      {title}
    </span>
  ) : null;
}

function revealThumbnail(element: HTMLButtonElement | null) {
  element?.scrollIntoView({ block: "nearest", inline: "nearest" });
}

function ImageThumbnails({
  images,
  index,
  threadId,
  move,
}: ImageGalleryThumbnails & {
  threadId: string;
  move: (entry: ImageGallery[number]) => void;
}) {
  const menu = useDesktopFileMenu();

  return (
    <ScrollArea.Root className="group relative shrink-0 bg-muted/30 px-4 pb-2">
      <span role="status" className="sr-only">
        {index + 1} / {images.length}
      </span>
      <ScrollArea.Viewport
        focusable={false}
        className={cn(
          SCROLL_FADE_X_WHEN_OVERFLOWING,
          "overscroll-x-contain scroll-px-6",
        )}
        onWheel={(event) => {
          if (
            !event.ctrlKey &&
            !event.metaKey &&
            !event.shiftKey &&
            !event.deltaX
          ) {
            event.currentTarget.scrollLeft += event.deltaY;
          }
        }}
      >
        <ScrollArea.Content className="mx-auto flex w-max gap-2 px-1.5 pt-1.5 pb-3">
          {images.map((image, position) => {
            const selected = position === index;
            return (
              <ToggleButton
                key={image.id}
                onContextMenu={(event) => {
                  const { url, filename, shareAvailable } = image.ref;
                  menu(event, {
                    url,
                    filename,
                    threadId,
                    shareAvailable,
                    image: true,
                    preview: selected
                      ? undefined
                      : () => {
                          move(image);
                        },
                  });
                }}
                ref={selected ? revealThumbnail : undefined}
                selected={selected}
                tabIndex={selected ? 0 : -1}

                onClick={() => {
                  move(image);
                }}
                onKeyDown={(event) => {
                  if (
                    event.defaultPrevented ||
                    event.nativeEvent.isComposing ||
                    event.altKey ||
                    event.ctrlKey ||
                    event.metaKey ||
                    event.shiftKey
                  ) {
                    return;
                  }
                  const offset =
                    event.key === "ArrowLeft"
                      ? -1
                      : event.key === "ArrowRight"
                        ? 1
                        : 0;
                  const target = images[position + offset];
                  const next =
                    event.currentTarget.parentElement?.children[
                      position + offset
                    ];
                  if (offset && target && next instanceof HTMLButtonElement) {
                    event.preventDefault();
                    next.focus({ preventScroll: true });
                    move(target);
                  }
                }}
                className={cn(
                  "relative size-12 shrink-0 overflow-hidden border-(length:--border-width-emphasis) bg-muted p-0 hover:opacity-90 sm:size-14",
                  selected
                    ? "border-primary dark:border-primary"
                    : "border-transparent",
                )}
              >
                <ThumbnailImage
                  image={image}
                  position={position + 1}
                  total={images.length}
                />
              </ToggleButton>
            );
          })}
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar orientation="horizontal" />
    </ScrollArea.Root>
  );
}
