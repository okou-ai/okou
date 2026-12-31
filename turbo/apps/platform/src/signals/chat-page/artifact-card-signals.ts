import {
  createArtifactSubscription,
  type createMessageArtifactDetails,
  type MessageArtifactReads,
} from "./chat-artifact-preview.ts";
import { command, computed, type Computed } from "ccstate";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import {
  createTextPreviewComputed,
  isTextPreviewKind,
  type TextPreviewComputed,
} from "../text-preview.ts";
import {
  attachmentThumbnailUrl,
  readPreviewThumbnailSource,
  createAttachmentPreviewSignals,
  type AttachmentThumbnailSource,
  shouldRefreshArtifactPreview,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import {
  createImageLoadSignals,
  type ImageLoadSignals,
} from "../image-load.ts";
import { apiClient$ } from "../api-client.ts";
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import { isOfficeFilePreview } from "../../views/okou-page/office-file-preview.ts";

export type ArtifactKind =
  | "image"
  | "video"
  | "audio"
  | "markdown"
  | "text"
  | "json"
  | "csv"
  | "pdf"
  | "html"
  | "file";

export interface ArtifactDescriptor {
  readonly title?: string;
  readonly artifactId?: string;
  readonly filename: string;
  readonly url: string;
  readonly contentType?: string;
  readonly kind: ArtifactKind;
}

export interface ArtifactSignals
  extends ArtifactDescriptor, AttachmentPreviewSignals {
  readonly artifactReads?: MessageArtifactReads;
  readonly descriptor$: Computed<Promise<ArtifactDescriptor>>;
  /** Whether the initial descriptor supports inline preview in chat. */
  readonly previewSupported: boolean;
  /** Resolved inline preview support after detail metadata loads. */
  readonly previewSupported$: Computed<Promise<boolean>>;
  /** Load state of the card's presented image (the image itself, or a poster). */
  readonly previewImageLoad: ImageLoadSignals;
  readonly previewImageSource$: Computed<
    Promise<AttachmentThumbnailSource | undefined>
  >;
  readonly previewImageUrl$: Computed<Promise<string | undefined>>;
  readonly text$?: TextPreviewComputed;
}

/**
 * Non-file kinds and Office documents render inline in the sidebar; ZIP
 * archives and other unpreviewable `file` artifacts do not have inline preview.
 */
export function isArtifactPreviewSupported(
  descriptor: Pick<ArtifactDescriptor, "kind" | "filename">,
): boolean {
  return descriptor.kind !== "file" || isOfficeFilePreview(descriptor.filename);
}

type CardSource = ArtifactDescriptor & { readonly linkOnly?: boolean };
export type ArtifactCardSignalsRegistry = CardSignalsRegistry<
  CardSource,
  ArtifactSignals
>;

// 2x Retina target for the w-[min(100%,400px)] aspect-[16/10] media card cover.
const ARTIFACT_PREVIEW_COVER_SIZE = { width: 800, height: 500 } as const;

export function createArtifactSignals(
  descriptor: ArtifactDescriptor,
  artifactReads?: MessageArtifactReads,
): ArtifactSignals {
  const ownerArtifactId$ = artifactReads
    ? computed(async (get) => {
        return (await get(artifactReads.detail$))?.owner?.artifactId;
      })
    : undefined;
  const preview = createAttachmentPreviewSignals(descriptor.url, {
    contentType: descriptor.contentType,
    artifactId$: ownerArtifactId$,
  });
  const descriptor$ = computed(async (get): Promise<ArtifactDescriptor> => {
    if (descriptor.kind !== "file" || !artifactReads) {
      return descriptor;
    }
    const detail = await get(artifactReads.detail$);
    if (!detail) {
      return descriptor;
    }
    const kind = detail.preview.kind;
    return {
      ...descriptor,
      filename: detail.filename,
      title: detail.owner?.title ?? detail.title,
      artifactId: detail.owner?.artifactId,
      contentType: detail.contentType,
      kind: kind === "website" || kind === "presentation-html" ? "html" : kind,
    };
  });
  const previewSupported = isArtifactPreviewSupported(descriptor);
  const previewSupported$ = computed(async (get): Promise<boolean> => {
    return isArtifactPreviewSupported(await get(descriptor$));
  });
  const previewImageLoad = createImageLoadSignals();
  const previewImageSource$ = computed(async (get) => {
    const { kind } =
      descriptor.kind === "file" ? await get(descriptor$) : descriptor;
    if (kind !== "html" && kind !== "video") {
      return undefined;
    }
    const cover = await get(preview.coverSource$);
    if (cover) {
      return cover;
    }
    let url: string | undefined;
    if (artifactReads) {
      const metadata = (await get(artifactReads.detail$))?.preview;
      if (metadata?.kind === "video") {
        url = metadata.posterUrl;
      } else if (metadata && "coverUrl" in metadata) {
        url = metadata.coverUrl;
      }
    }
    return url ? readPreviewThumbnailSource(get(apiClient$), url) : undefined;
  });
  const previewImageUrl$ = computed(async (get) => {
    const source = await get(previewImageSource$);
    return source
      ? attachmentThumbnailUrl(source, ARTIFACT_PREVIEW_COVER_SIZE)
      : undefined;
  });
  return {
    ...descriptor,
    descriptor$,
    previewSupported,
    previewSupported$,
    artifactReads,
    previewImageLoad,
    previewImageSource$,
    previewImageUrl$,
    ...preview,
    ...(isTextPreviewKind(descriptor.kind) || descriptor.kind === "file"
      ? {
          text$: createTextPreviewComputed(
            descriptor.url,
            preview.resourceUrl$,
          ),
        }
      : {}),
  };
}

const noSubscription$ = command(() => {});

export function createArtifactCardSignalsRegistry(
  details: ReturnType<typeof createMessageArtifactDetails>,
): ArtifactCardSignalsRegistry {
  const registry = createCardSignalsRegistry(
    (entry: { descriptor: CardSource; reads: MessageArtifactReads }) => {
      const url = publicAttachmentUrl(entry.descriptor.url);
      return entry.descriptor.linkOnly ? "link:" + url : url;
    },
    ({ descriptor, reads }) => {
      const card = createArtifactSignals(descriptor, reads);
      // Text links have no running preview. Match live cards against the
      // artifact ID already resolved with their preview grant instead of
      // forcing an unread detail lookup on unrelated publication notices.
      const artifactId$ = computed(async (get) => {
        return (await get(card.presignedToken$))?.artifactId;
      });
      const subscribe$ =
        !descriptor.linkOnly && shouldRefreshArtifactPreview(card.kind)
          ? createArtifactSubscription(reads, {
              artifactId$,
              refreshPreview$: card.refresh$,
            })
          : noSubscription$;
      return { ...card, subscribe$ };
    },
    (card) => {
      return card.subscribe$;
    },
  );
  return {
    ...registry,
    register$: command(({ set }, descriptor) => {
      return set(registry.register$, {
        descriptor,
        reads: set(details.register$, descriptor.url),
      });
    }),
  };
}
