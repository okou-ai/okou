import { hostedSiteLabel } from "@okouai/core/hosted-site-preview";
import { command, computed, state, type Computed, type State } from "ccstate";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import {
  resolveArtifactImageTransformOrigin,
  resolveEditableHostedSiteDomain,
} from "../lib/platform-host.ts";
import { publicAttachmentUrl } from "../views/okou-page/attachment-url.ts";
import { artifactCatalogContract } from "@okouai/api-contracts/client/artifact-catalog";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { hostContract } from "@okouai/api-contracts/client/host";
import { clerk$ } from "./auth.ts";
import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import type { ArtifactShareTarget } from "@okouai/api-contracts/contracts/artifact-shares";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import { authenticatedWebFile, tryParseUrl } from "../lib/message-url.ts";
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
  readonly title?: string;
  readonly filename?: string;
  readonly voiceDurationSeconds?: number;
  /** The temporary URL that authorizes this browser to load the resource. */
  readonly token: string;
  readonly expiresAt: string | null;
  readonly contentType?: string;
  /** Independent screenshot or video poster, resolved separately from HTML. */
  readonly previewImageUrl?: string | null;
  /** Stable catalog artifact ID for matching `artifact:changed` notifications. */
  readonly artifactId?: string;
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
    title: response.body.title,
    filename: response.body.filename,
    expiresAt: response.body.expiresAt,
    contentType: response.body.contentType,
    previewImageUrl: response.body.previewImageUrl,
    ...(response.body.artifactId
      ? { artifactId: response.body.artifactId }
      : {}),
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

export async function readWebFileToken(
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

function isEditableHostedSiteUrl(url: string): boolean {
  const source = tryParseUrl(url);
  if (!source) {
    return false;
  }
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

function toHostedSiteToken(
  url: string,
  body: {
    readonly url: string;
    readonly expiresAt: string | null;
    readonly previewImageUrl?: string;
  },
  artifactId?: string,
): AttachmentPresignedToken {
  const source = new URL(url);
  const resource = new URL(body.url);
  resource.pathname = source.pathname;
  resource.search = source.search;
  resource.hash = source.hash;
  return {
    token: body.expiresAt === null ? url : resource.href,
    expiresAt: body.expiresAt,
    previewImageUrl: body.previewImageUrl,
    ...(artifactId ? { artifactId } : {}),
    publicUrl: url,
  };
}

async function readArtifactSiteToken(
  client: ApiClientFactory,
  artifactId: string,
  url: string,
): Promise<AttachmentPresignedToken> {
  const response = await accept(
    client(artifactCatalogContract).preview({
      params: { artifactId },
      fetchOptions: { cache: "no-store" },
    }),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return toHostedSiteToken(url, response.body, artifactId);
}

async function readHostedSiteToken(
  client: ApiClientFactory,
  url: string,
): Promise<AttachmentPresignedToken> {
  const source = new URL(url);
  const response = await accept(
    client(hostContract).sitePreview({
      params: { publicSlug: hostedSiteLabel(source.hostname) },
      query: { hostname: source.hostname },
      fetchOptions: { cache: "no-store" },
    }),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return toHostedSiteToken(url, response.body);
}

function readFileToken(
  client: ApiClientFactory,
  url: string,
  showErrorToast: boolean,
) {
  const reference = parseArtifactReference(url, location.origin);
  if (reference) {
    return readArtifactReferenceToken(client, reference, showErrorToast);
  }
  const file = authenticatedWebFile(url);
  return file ? readWebFileToken(client, file.id, showErrorToast) : null;
}

async function readPreviewFileToken(
  client: ApiClientFactory,
  url: string,
  showErrorToast: boolean,
) {
  const token = await readFileToken(client, url, showErrorToast);
  return token?.expiresAt && Date.parse(token.expiresAt) <= now()
    ? readFileToken(client, url, showErrorToast)
    : token;
}

function createAttachmentPresignedToken$(
  url: string,
  refreshVersion$: State<number>,
  showErrorToast: boolean,
  artifactId$?: Computed<Promise<string | undefined>>,
): Computed<Promise<AttachmentPresignedToken | null>> {
  if (isEditableHostedSiteUrl(url)) {
    const currentSource$ = createCurrentUrl$(url);
    const isDeployment = hostedSiteLabel(new URL(url).hostname).startsWith(
      "dpl-",
    );
    return computed(async (get) => {
      get(refreshVersion$);
      const source = get(currentSource$);
      if (!(await get(clerk$)).user) {
        return null;
      }
      const artifactId =
        !isDeployment && artifactId$ ? await get(artifactId$) : undefined;
      return artifactId
        ? readArtifactSiteToken(get(apiClient$), artifactId, source)
        : readHostedSiteToken(get(apiClient$), source);
    });
  }
  if (
    !parseArtifactReference(url, location.origin) &&
    !authenticatedWebFile(url)
  ) {
    return computed(() => {
      return Promise.resolve(null);
    });
  }
  return computed((get) => {
    get(refreshVersion$);
    return readPreviewFileToken(get(apiClient$), url, showErrorToast);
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

/** A poster has no toolbar or separate refresh lifecycle. */
export async function readPreviewThumbnailSource(
  client: ApiClientFactory,
  inputUrl: string,
) {
  const url = publicAttachmentUrl(inputUrl);
  const token = await readPreviewFileToken(client, url, false);
  return { url: token?.token ?? url, contentType: token?.contentType };
}

/** Covers only need an image URL, never the interactive preview's controls. */
export async function readAttachmentThumbnail(
  client: ApiClientFactory,
  url: string,
  size: AttachmentThumbnailSize,
) {
  const token = await readFileToken(client, url, false);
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
    (genericType && /\.heic$/iu.test(tryParseUrl(source.url)?.pathname ?? ""));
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

/** A sidebar shares one resolution between the preview and its actions. */
export async function resolveArtifactSiteSidebarPreview(
  client: ApiClientFactory,
  artifactId: string,
  url: string,
) {
  const token = await readArtifactSiteToken(client, artifactId, url);
  return {
    resourceUrl: token.token,
    imageUrl: resolveBrowserImageUrl({
      url: token.token,
      contentType: "text/html",
    }),
    shareUrl: url,
    artifactId,
    artifactShareIdentity: undefined,
  };
}

export async function resolveSidebarPreview(
  client: ApiClientFactory,
  url: string,
  contentType?: string,
) {
  const token = isEditableHostedSiteUrl(url)
    ? await readHostedSiteToken(client, url)
    : await readPreviewFileToken(client, url, true);
  const resourceUrl = token?.token ?? url;
  return {
    resourceUrl,
    imageUrl: resolveBrowserImageUrl({
      url: resourceUrl,
      contentType: contentType ?? token?.contentType,
    }),
    shareUrl: token ? token.publicUrl : url,
    artifactId: token?.artifactId,
    artifactShareIdentity: token?.artifactShareIdentity,
  };
}

interface AttachmentPreviewOptions {
  readonly contentType?: string;
  readonly showErrorToast?: boolean;
  readonly resolvedToken?: AttachmentPresignedToken;
  readonly thumbnailSize?: AttachmentThumbnailSize;
  readonly artifactId$?: Computed<Promise<string | undefined>>;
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
    // 2x Retina default for the w-[200px] aspect-[10/9] inline Markdown thumbnail.
    thumbnailSize = { width: 400, height: 360 },
    artifactId$,
  } = options;
  const url = publicAttachmentUrl(inputUrl);
  const refreshVersion$ = state(0);
  const refresh$ = command(({ set }) => {
    set(refreshVersion$, (version) => {
      return version + 1;
    });
  });
  const presignedToken$ = resolvedToken
    ? computed(() => {
        return Promise.resolve(resolvedToken);
      })
    : createAttachmentPresignedToken$(
        url,
        refreshVersion$,
        showErrorToast,
        artifactId$,
      );
  const resourceUrl$ = computed(async (get) => {
    get(refreshVersion$);
    const resource = (await get(presignedToken$))?.token ?? url;
    return get(createCurrentUrl$(resource));
  });
  const shareUrl$ = computed(async (get) => {
    // A canonical share address does not depend on a temporary preview grant.
    if (!resolvedToken && isEditableHostedSiteUrl(url)) {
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
  const coverSource$ = computed(async (get) => {
    const cover = (await get(presignedToken$))?.previewImageUrl;
    return cover
      ? readPreviewThumbnailSource(get(apiClient$), cover)
      : undefined;
  });
  const thumbnailUrl$ = computed(async (get) => {
    return attachmentThumbnailUrl(await get(thumbnailSource$), thumbnailSize);
  });
  const imageUrl$ = computed(async (get) => {
    return resolveBrowserImageUrl(await get(thumbnailSource$));
  });
  return {
    refresh$,
    linkUrl$: resourceUrl$,
    presignedToken$,
    resourceUrl$,
    imageUrl$,
    shareUrl$,
    artifactShareIdentity$,
    thumbnailSource$,
    coverSource$,
    thumbnailUrl$,
  };
}

export type AttachmentPreviewSignals = ReturnType<
  typeof createAttachmentPreviewSignals
>;

interface AttachmentPreviewSource {
  readonly url: string;
  readonly contentType?: string;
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
    })
  );
}

export function createAttachmentResourceUrl$(url: string) {
  return createAttachmentPreviewSignals(url).resourceUrl$;
}
