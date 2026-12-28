import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { panelSearchParams$, replacePanelParams$ } from "../route.ts";
import { command, computed, state } from "ccstate";
import { selectArtifactPreviewSessions$ } from "../artifact-preview-sessions.ts";
import { createAttachmentPreviewSignals } from "../attachment-resource-url.ts";
import { queryChatEventDatabase$ } from "../chat-database/signals.ts";
import { resetSignal, throwIfAbort } from "../utils.ts";
import { createZoomableImageCanvasSignals } from "../zoomable-image-canvas.ts";
import { createMessageArtifactDetails } from "./chat-artifact-preview.ts";
import { isPreviewableChatUrl } from "./parse-body-blocks.ts";
import { galleryCandidates } from "./image-gallery.ts";
import type { ArtifactRef } from "./thread-panel.ts";

export const imagePanelCanvas = createZoomableImageCanvasSignals();
const fullscreen$ = state(false);
const resetImage$ = resetSignal();

export const imageLocation$ = computed((get) => {
  const params = get(panelSearchParams$);
  const threadId = params.get("pnl_threadId");
  const groupId = params.get("pnl_groupId");
  const imageId = params.get("pnl_imageId");
  return params.get("pnl_type") === "image" && threadId && groupId && imageId
    ? { threadId, groupId, imageId }
    : null;
});

export type ImageLocation = NonNullable<ReturnType<typeof imageLocation$.read>>;

const readGalleryCandidates$ = command(
  async ({ get, set }, location: ImageLocation, signal: AbortSignal) => {
    const { threadId, groupId, imageId } = location;
    const range = {
      dataKey: { kind: "chat-event", threadId },
      runFromEventId: groupId,
    } as const;
    const rows = await set(
      queryChatEventDatabase$,
      { ...range, consistency: "cache-only" },
      signal,
    );
    signal.throwIfAborted();
    const mediaGalleryEnabled = (await get(featureSwitches$))[
      FeatureSwitchKey.ChatMediaGallery
    ];
    signal.throwIfAborted();
    const cached = galleryCandidates(rows, groupId, mediaGalleryEnabled);
    if (cached.candidates.has(imageId)) {
      return cached;
    }
    // A link may point past the local cursor even when the anchor is cached.
    const rowsAfterSync = await set(
      queryChatEventDatabase$,
      { ...range, consistency: "catch-up" },
      signal,
    );
    signal.throwIfAborted();
    return galleryCandidates(rowsAfterSync, groupId, mediaGalleryEnabled);
  },
);

const readGallery$ = command(
  async ({ get, set }, location: ImageLocation, signal: AbortSignal) => {
    const gallery = await set(readGalleryCandidates$, location, signal);
    signal.throwIfAborted();
    const { candidates, shareAvailable } = gallery;
    const { threadId } = location;
    const details = createMessageArtifactDetails(threadId);

    const entries = await Promise.allSettled(
      [...candidates].map(async ([id, item]) => {
        const artifactReads = set(details.register$, item.url);
        let { filename, contentType } = item;
        if (item.kind === "file") {
          const detail = await get(artifactReads.detail$);
          signal.throwIfAborted();
          if (detail?.preview.kind !== "image") {
            return null;
          }
          ({ filename, contentType } = detail);
        }
        const ref = {
          ...createAttachmentPreviewSignals(item.url, {
            contentType,
            showErrorToast: false,
            thumbnailSize: { width: 128, height: 2048 },
          }),
          kind: "image",
          url: item.url,
          filename,
          contentType,
          shareAvailable: shareAvailable && isPreviewableChatUrl(item.url),
          artifactReads,
        } satisfies ArtifactRef;
        return { id, ref };
      }),
    );
    signal.throwIfAborted();
    // Unavailable siblings must not block an independently resolved image.
    const ids = [...candidates.keys()];
    return entries.flatMap((entry, index) => {
      if (entry.status === "rejected") {
        throwIfAbort(entry.reason);
        if (ids[index] === location.imageId) {
          throw entry.reason;
        }
        return [];
      }
      return entry.value ? [entry.value] : [];
    });
  },
);

type Gallery = Awaited<ReturnType<typeof readGallery$.write>>;
const gallery$ = state<Promise<Gallery> | null>(null);
export const imageGallery$ = computed((get) => {
  return get(gallery$);
});
export const imageFullscreen$ = computed((get) => {
  return get(fullscreen$);
});
export function selectGalleryEntry(
  images: Gallery | null | undefined,
  imageId: string,
  showThumbnails: boolean,
) {
  const index =
    images?.findIndex(({ id }) => {
      return id === imageId;
    }) ?? -1;
  return {
    current: images?.[index]?.ref,
    thumbnails:
      images && images.length > 1 && index >= 0 && showThumbnails
        ? { images, index }
        : undefined,
    previous: images?.[index - 1]?.id,
    next: index < 0 ? undefined : images?.[index + 1]?.id,
  };
}
export type ImageGalleryThumbnails = NonNullable<
  ReturnType<typeof selectGalleryEntry>["thumbnails"]
>;

interface ImageSession {
  readonly signal: AbortSignal;
}

const imageSession$ = state<ImageSession | null>(null);
export const readImageOwner$ = command(({ get }) => {
  return get(imageSession$)?.signal;
});
export const selectGalleryImage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const request = get(gallery$);
    const images = request ? await request : null;
    signal.throwIfAborted();
    const location = get(imageLocation$);
    const ref =
      location && images
        ? selectGalleryEntry(images, location.imageId, false).current
        : undefined;
    const owner = set(resetImage$, signal);
    set(imageSession$, ref ? { signal: owner } : null);
    set(imagePanelCanvas.reset$);
    if (ref) {
      set(
        selectArtifactPreviewSessions$,
        "sidebar",
        {
          url: ref.url,
          shareAvailable: ref.shareAvailable,
          artifactShareIdentity$: ref.artifactShareIdentity$,
        },
        owner,
      );
    }
  },
);

export const setupImagePanel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const location = get(imageLocation$);
    if (!location) {
      return;
    }
    signal.addEventListener(
      "abort",
      () => {
        set(gallery$, null);
        set(imageSession$, null);
        set(fullscreen$, false);
      },
      { once: true },
    );
    const request = set(readGallery$, location, signal);
    set(gallery$, request);
    await set(selectGalleryImage$, signal);
  },
);

export const toggleImageFullscreen$ = command(({ set }) => {
  set(imagePanelCanvas.reset$);
  set(fullscreen$, (active) => {
    return !active;
  });
});
export const navigateGallery$ = command(({ get, set }, imageId: string) => {
  if (imageId && imageId !== get(imageLocation$)?.imageId) {
    const next = new URLSearchParams(get(panelSearchParams$));
    next.set("pnl_imageId", imageId);
    set(replacePanelParams$, next);
  }
});
