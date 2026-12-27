import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import {
  resolveArtifactImageTransformOrigin,
  resolveEditableHostedSiteDomain,
} from "../lib/platform-host.ts";
import { publicAttachmentUrl } from "../views/okou-page/attachment-url.ts";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { hostContract } from "@okouai/api-contracts/client/host";
import { clerk$ } from "./auth.ts";
import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import type { ArtifactShareTarget } from "@okouai/api-contracts/contracts/artifact-shares";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import { authenticatedWebFile } from "../lib/message-url.ts";
import { apiClient$, type ApiClientFactory } from "./api-client.ts";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "./hosted-site-url-changes.ts";

export interface ArtifactShareIdentity {
  readonly artifactId?: string;
  readonly target: ArtifactShareTarget;
  readonly sharedThreadSnapshot?: true;
}

interface AttachmentPresignedToken {
  readonly voiceDurationSeconds?: number;
  /** The temporary URL that authorizes this browser to load the resource. */
  readonly token: string;
  readonly expiresAt: string | null;
  readonly contentType?: string;
  /** Independent screenshot or video poster, resolved separately from HTML. */
  readonly previewImageUrl?: string | null;
  /** Stable resource identity returned while resolving an artifact reference. */
  readonly artifactShareIdentity?: ArtifactShareIdentity;
  /**
   * Stable URL that another viewer can open. A signature cannot be converted
   * into one, so null means no independent sharing address was resolved.
   */
  readonly publicUrl: string | null;
}

interface ArtifactReference {
  readonly hash: string;
  readonly extension: string;
  readonly fragment: string;
}

function withFragment(url: string, fragment: string): string {
  const parsed = new URL(url);
  parsed.hash = fragment;
  return parsed.href;
}

async function readArtifactReferenceToken(
  client: ApiClientFactory,
  reference: ArtifactReference,
  showErrorToast: boolean,
): Promise<AttachmentPresignedToken> {
  const response = await accept(
    client(artifactReferencesContract).resolve({
      params: { reference: `${reference.hash}${reference.extension}` },
      fetchOptions: { cache: "no-store" },
    }),
    [200],
    undefined,
    { showErrorToast },
  );
  return {
    token: withFragment(response.body.url, reference.fragment),
    expiresAt: response.body.expiresAt,
    contentType: response.body.contentType,
    previewImageUrl: response.body.previewImageUrl,
    artifactShareIdentity: {
      ...(response.body.artifactId
        ? { artifactId: response.body.artifactId }
        : {}),
      target: response.body.target,
      ...(response.body.sharedThreadSnapshot
        ? { sharedThreadSnapshot: true as const }
        : {}),
    },
    publicUrl: null,
  };
}

async function readWebFileToken(
  createClient: ApiClientFactory,
  fileId: string,
  showErrorToast: boolean,
): Promise<AttachmentPresignedToken> {
  const client = createClient(webFilesContract);
  const response = await accept(
    client.fileUrl({
      query: { file_id: fileId },
      fetchOptions: { cache: "no-store" },
    }),
    [200],
    undefined,
    { showErrorToast },
  );
  return {
    token: response.body.url,
    expiresAt: response.body.expiresAt,
    voiceDurationSeconds: response.body.voiceDurationSeconds,
    previewImageUrl: response.body.previewImageUrl,
    publicUrl: response.body.publicUrl,
  };
}

function isEditableHostedSiteUrl(source: URL): boolean {
  const domain = resolveEditableHostedSiteDomain();
  const label = source.hostname.endsWith(`.${domain}`)
    ? source.hostname.slice(0, -domain.length - 1)
    : "";
  return /^[a-z0-9][a-z0-9-]*$/u.test(label) && !/^(?:pv|ps|sh)-/u.test(label);
}

// A new preview promise replaces the running iframe. Subscribe to the
// effective URL so unrelated renames and page changes leave it running.
function createCurrentUrl$(url: string) {
  return computed((get) => {
    return currentHostedSiteUrl(url, get(hostedSiteUrlChanges$));
  });
}

function createAttachmentPresignedToken$(
  url: string,
  refreshVersion$: State<number>,
  showErrorToast: boolean,
): Computed<Promise<AttachmentPresignedToken | null>> {
  const reference = parseArtifactReference(url, location.origin);
  if (reference) {
    return computed((get) => {
      get(refreshVersion$);
      return readArtifactReferenceToken(
        get(apiClient$),
        reference,
        showErrorToast,
      );
    });
  }
  const file = authenticatedWebFile(url);
  if (file) {
    return computed((get) => {
      get(refreshVersion$);
      return readWebFileToken(get(apiClient$), file.id, showErrorToast);
    });
  }
  if (URL.canParse(url)) {
    const source = new URL(url);
    if (isEditableHostedSiteUrl(source)) {
      const currentSource$ = createCurrentUrl$(url);
      return computed(async (get) => {
        get(refreshVersion$);
        const currentSourceUrl = get(currentSource$);
        const currentSource = new URL(currentSourceUrl);
        if (!(await get(clerk$)).user) {
          return null;
        }
        const response = await accept(
          get(apiClient$)(hostContract).sitePreview({
            params: { publicSlug: currentSource.hostname.split(".")[0]! },
            query: { hostname: currentSource.hostname },
            fetchOptions: { cache: "no-store" },
          }),
          [200],
          undefined,
          { showErrorToast: false },
        );
        const resource = new URL(response.body.url);
        resource.pathname = currentSource.pathname;
        resource.search = currentSource.search;
        resource.hash = currentSource.hash;
        return {
          token:
            response.body.expiresAt === null ? currentSourceUrl : resource.href,
          expiresAt: response.body.expiresAt,
          previewImageUrl: response.body.previewImageUrl,
          publicUrl: currentSourceUrl,
        };
      });
    }
  }
  return computed(() => {
    return Promise.resolve(null);
  });
}

/** File previews retain their selected version when the catalog changes. */
export function shouldRefreshArtifactPreview(kind: string): boolean {
  return !["markdown", "text", "json", "csv", "pdf", "file"].includes(kind);
}

interface AttachmentThumbnailSize {
  readonly width: number;
  readonly height?: number;
}

export interface AttachmentThumbnailSource {
  readonly url: string;
  readonly contentType?: string;
}

export function attachmentThumbnailUrl(
  source: AttachmentThumbnailSource,
  size: AttachmentThumbnailSize,
): string {
  return r2ImageTransformUrl(
    source.url,
    { ...size, contentType: source.contentType },
    resolveArtifactImageTransformOrigin(),
  );
}

/** Covers only need an image URL, never the interactive preview's controls. */
export async function readAttachmentThumbnail(
  client: ApiClientFactory,
  url: string,
  size: AttachmentThumbnailSize,
) {
  const reference = parseArtifactReference(url, location.origin);
  const file = authenticatedWebFile(url);
  const token = reference
    ? await readArtifactReferenceToken(client, reference, false)
    : file
      ? await readWebFileToken(client, file.id, false)
      : null;
  return attachmentThumbnailUrl(
    { url: token?.token ?? url, contentType: token?.contentType },
    size,
  );
}

function resolveBrowserImageUrl(source: AttachmentThumbnailSource): string {
  const type = source.contentType?.split(";")[0]?.trim().toLowerCase();
  const genericType =
    !type || type === "application/octet-stream" || type === "image/*";
  const isHeic =
    type === "image/heic" ||
    (genericType &&
      URL.canParse(source.url) &&
      /\.heic$/iu.test(new URL(source.url).pathname));
  // Convert HEIC for browsers without a native decoder, at its original
  // dimensions rather than the thumbnail size. Downloads keep resourceUrl$.
  return isHeic
    ? r2ImageTransformUrl(
        source.url,
        { contentType: "image/heic" },
        resolveArtifactImageTransformOrigin(),
      )
    : source.url;
}

interface AttachmentPreviewOptions {
  readonly contentType?: string;
  readonly showErrorToast?: boolean;
  readonly resolvedToken?: AttachmentPresignedToken;
  readonly refreshOnArtifactChange?: boolean;
  readonly thumbnailSize?: AttachmentThumbnailSize;
}

/** Share resource resolution until its owning preview is refreshed. */
export function createAttachmentPreviewSignals(
  inputUrl: string,
  options: AttachmentPreviewOptions = {},
) {
  const {
    contentType,
    resolvedToken,
    showErrorToast = true,
    refreshOnArtifactChange = true,
    // 2x Retina default for the w-[200px] aspect-[10/9] inline Markdown thumbnail.
    thumbnailSize = { width: 400, height: 360 },
  } = options;
  const url = publicAttachmentUrl(inputUrl);
  const refreshVersion$ = state(0);
  const refresh$ = command(({ set }) => {
    set(refreshVersion$, (version) => {
      return version + 1;
    });
  });
  const refreshOnArtifactChange$ = command(({ set }) => {
    if (refreshOnArtifactChange) {
      set(refresh$);
    }
  });
  const presignedToken$ = resolvedToken
    ? computed(() => {
        return Promise.resolve(resolvedToken);
      })
    : createAttachmentPresignedToken$(url, refreshVersion$, showErrorToast);
  // Failed reads stay visible for this visit. The next deliberate open can
  // invalidate just this version without discarding a newer or usable preview.
  const retryVersion$ = state<number | null>(null);
  const refreshOnOpen$ = command(
    async (
      { get, set },
      content$: Computed<Promise<unknown>> | undefined,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (refreshOnArtifactChange) {
        return;
      }
      if (get(retryVersion$) === get(refreshVersion$)) {
        set(refresh$);
      }
      let version = get(refreshVersion$);
      let reusable = false;
      using _preview = {
        [Symbol.dispose]() {
          if (
            !reusable &&
            !signal.aborted &&
            version === get(refreshVersion$)
          ) {
            set(retryVersion$, version);
          }
        },
      };
      const token = await get(presignedToken$);
      signal.throwIfAborted();
      if (version !== get(refreshVersion$)) {
        return;
      }
      if (token?.expiresAt && Date.parse(token.expiresAt) <= now()) {
        set(refresh$);
        version = get(refreshVersion$);
      }
      if (content$) {
        await get(content$);
        signal.throwIfAborted();
      }
      reusable = true;
    },
  );
  const resourceUrl$ = computed(async (get) => {
    get(refreshVersion$);
    const resource = (await get(presignedToken$))?.token ?? url;
    return get(createCurrentUrl$(resource));
  });
  const shareUrl$ = computed(async (get) => {
    // A canonical share address does not depend on a temporary preview grant.
    if (
      !resolvedToken &&
      URL.canParse(url) &&
      isEditableHostedSiteUrl(new URL(url))
    ) {
      return get(createCurrentUrl$(url));
    }
    const token = await get(presignedToken$);
    const shareUrl = token === null ? url : token.publicUrl;
    return shareUrl === null ? null : get(createCurrentUrl$(shareUrl));
  });
  const artifactShareIdentity$ = computed(async (get) => {
    return (await get(presignedToken$))?.artifactShareIdentity ?? null;
  });
  const thumbnailSource$ = computed(
    async (get): Promise<AttachmentThumbnailSource> => {
      const token = await get(presignedToken$);
      return {
        url: await get(resourceUrl$),
        contentType: contentType ?? token?.contentType,
      };
    },
  );
  const thumbnailUrl$ = computed(async (get) => {
    return attachmentThumbnailUrl(await get(thumbnailSource$), thumbnailSize);
  });
  const imageUrl$ = computed(async (get) => {
    return resolveBrowserImageUrl(await get(thumbnailSource$));
  });
  return {
    refresh$,
    refreshOnArtifactChange$,
    refreshOnOpen$,
    linkUrl$: resourceUrl$,
    presignedToken$,
    resourceUrl$,
    imageUrl$,
    shareUrl$,
    artifactShareIdentity$,
    thumbnailSource$,
    thumbnailUrl$,
  };
}

export type AttachmentPreviewSignals = ReturnType<
  typeof createAttachmentPreviewSignals
>;

interface AttachmentPreviewSource {
  readonly url: string;
  readonly contentType?: string;
  readonly refreshOnArtifactChange?: boolean;
  readonly preview?: AttachmentPreviewSignals;
}

/**
 * Keep one resource-resolution graph with the surface that owns a preview.
 * Callers pass that graph through cards, dialogs, and sidebars; only a caller
 * without an owner yet creates it here.
 */
export function attachmentPreviewSignalsFor(
  source: AttachmentPreviewSource,
): AttachmentPreviewSignals {
  return (
    source.preview ??
    createAttachmentPreviewSignals(source.url, {
      contentType: source.contentType,
      refreshOnArtifactChange: source.refreshOnArtifactChange,
    })
  );
}

interface AttachmentPreviewRegistry {
  /** Refresh mutable previews without reloading retained file versions. */
  readonly refresh$: Command<void, []>;
  /** Get or create the one preview graph owned for a canonical resource URL. */
  readonly register$: Command<
    AttachmentPreviewSignals,
    [AttachmentPreviewSource]
  >;
}

/** A lifecycle-scoped registry for owners that retain multiple previews. */
export function createAttachmentPreviewRegistry(): AttachmentPreviewRegistry {
  const internalPreviewsByUrl$ = state<
    ReadonlyMap<string, AttachmentPreviewSignals>
  >(new Map());
  const register$ = command(
    (
      { get, set },
      source: AttachmentPreviewSource,
    ): AttachmentPreviewSignals => {
      const url = publicAttachmentUrl(source.url);
      const previews = get(internalPreviewsByUrl$);
      const existing = previews.get(url);
      if (existing) {
        return existing;
      }
      const preview = attachmentPreviewSignalsFor({
        url,
        contentType: source.contentType,
        refreshOnArtifactChange: source.refreshOnArtifactChange,
        ...(source.preview ? { preview: source.preview } : {}),
      });
      const next = new Map(previews);
      next.set(url, preview);
      set(internalPreviewsByUrl$, next);
      return preview;
    },
  );
  const refresh$ = command(({ get, set }) => {
    for (const preview of get(internalPreviewsByUrl$).values()) {
      set(preview.refreshOnArtifactChange$);
    }
  });
  return { register$, refresh$ };
}

export function createAttachmentResourceUrl$(url: string) {
  return createAttachmentPreviewSignals(url).resourceUrl$;
}
