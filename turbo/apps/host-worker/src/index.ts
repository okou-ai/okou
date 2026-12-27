import { hostedPreviewScope } from "@okouai/core/hosted-site-preview";
import {
  readSiteAssetGrant,
  setSiteAssetGrant,
  SITE_ASSET_GRANT_MS,
} from "./site-asset-grant";
import { serveSiteAsset, siteByteCache } from "./site-asset-cache";
import { HOSTED_DOMAIN_PROBE_HEADER } from "@okouai/api-contracts/contracts/hosted-site-domains";
import {
  authorizeSiteRequest,
  siteAccessHeaders,
  hostedSiteAuthCallback,
  hostedSiteRecoveryResponse,
  withSiteAuthHeaders,
  withHostedSiteAccess,
  type SiteAuthEnv,
} from "./site-access";
import {
  hostedSiteDownloadAuthorizationSchema,
  hostedSitePreviewGrantSchema,
} from "@okouai/api-contracts/contracts/hosted-site-access";
import {
  artifactDeliveryKey,
  artifactDeliveryRecordSchema,
  artifactDeliveryRegistrationKey,
  isArtifactDeliveryFilePath,
  type ArtifactDeliveryRecord,
} from "@okouai/api-contracts/contracts/artifact-delivery";
import {
  PRIVATE_ARTIFACT_CACHE_CONTROL,
  PRIVATE_NO_STORE_CACHE_CONTROL,
} from "@okouai/api-contracts/contracts/artifact-cache";
import {
  artifactSharePolicySchema,
  type ArtifactSharePolicy,
} from "@okouai/api-contracts/contracts/artifact-shares";
import {
  sharedThreadArtifactPolicyKey,
  sharedThreadArtifactPolicySchema,
  sharedThreadPolicyAudience,
} from "@okouai/api-contracts/contracts/shared-thread-artifacts";
import {
  serveArtifactThumbnail,
  type ImagesBinding,
} from "./artifact-thumbnail";
import {
  hostContract,
  isMutableHostedSitePath,
} from "@okouai/api-contracts/contracts/host";
import type { ArtifactOgTarget } from "@okouai/api-contracts/contracts/artifact-og";
import { withArtifactOg } from "./artifact-og";
import {
  standaloneSiteDocument,
  usesSiteViewport,
  withSiteBanner,
} from "./site-banner";
import { isSiteDownloadPath, siteDownloadResponse } from "./site-download";
import { hostedSiteFavorite } from "./site-favorite";
import { ownerDownloadFile, readOwnerDownloadGrant } from "./download-grant";

interface R2ObjectBody {
  readonly size: number;
  readonly body: ReadableStream;
  readonly httpEtag: string;
  writeHttpMetadata(headers: Headers): void;
}

interface R2Bucket {
  get(
    key: string,
    options?: {
      readonly range: { readonly offset: number; readonly length: number };
    },
  ): Promise<R2ObjectBody | null>;
  head(key: string): Promise<Pick<R2ObjectBody, "size" | "httpEtag"> | null>;
}

interface Env extends SiteAuthEnv {
  readonly OKOU_PREVIEW_JOB_REF?: string;
  readonly HOSTED_SITE_ASSET_GRANT_KEY?: string;
  readonly IMAGES?: ImagesBinding;
  readonly HOSTED_SITES_BUCKET: R2Bucket;
  readonly PRIVATE_ARTIFACTS_BUCKET?: R2Bucket;
  readonly PUBLIC_ARTIFACTS_BUCKET?: R2Bucket;
  readonly PUBLIC_ARTIFACT_HOST?: string;
  readonly HOST_DOMAIN: string;
  readonly OKOU_HOST_DOMAIN: string;
  /** Canonical authority for Site routing and visibility checks. */
  readonly HOSTED_SITE_API_ORIGIN?: string;
  readonly ARTIFACT_OG_API_ORIGIN?: string;
}

interface ExecutionContext {
  waitUntil(promise: Promise<unknown>): void;
}

/**
 * Hosted sites and artifacts live in one of two read-only storage layouts.
 * Objects issued on the original sites domain keep the legacy layout forever
 * (#28449); current writers use the current layout. The segments below are
 * persisted in R2 keys, stored records and cache keys, so they never change.
 */
type StorageLayout = "legacy" | "current";

const LAYOUT_SEGMENT = { legacy: "vm0", current: "okou" } as const;

type LayoutSegment = (typeof LAYOUT_SEGMENT)[StorageLayout];

function layoutOfSegment(segment: LayoutSegment): StorageLayout {
  switch (segment) {
    case LAYOUT_SEGMENT.legacy:
      return "legacy";
    case LAYOUT_SEGMENT.current:
      return "current";
  }
  throw new Error("Unknown storage layout segment");
}

interface ActiveSitePointer {
  readonly version: 1;
  /** Stored layout segment; objects written before it existed omit it. */
  readonly publicBrand?: LayoutSegment;
  readonly publicSlug: string;
  readonly siteId: string;
  readonly deploymentId: string;
  readonly deploymentVersion?: number;
  readonly artifactUrl?: string;
  readonly prefix: string;
  readonly manifestKey: string;
  readonly spaFallback: boolean;
  readonly updatedAt: string;
}

interface ManifestFile {
  readonly path: string;
  readonly size: number;
  readonly sha256: string;
  readonly contentType: string;
  readonly immutable?: boolean;
}

function isHtmlManifestFile(file: ManifestFile): boolean {
  const mediaType = file.contentType.split(";", 1)[0]!.trim().toLowerCase();
  return (
    /\.x?html?$/iu.test(file.path) ||
    mediaType === "application/xhtml+xml" ||
    mediaType.startsWith("text/html")
  );
}

interface HostedSiteManifest {
  readonly version: 1;
  readonly immutableContent?: true;
  readonly access?: "owner-private-v1";
  /** Stored layout segment; objects written before it existed omit it. */
  readonly publicBrand?: LayoutSegment;
  readonly deploymentId: string;
  readonly siteId: string;
  readonly publicSlug: string;
  readonly createdAt: string;
  readonly spaFallback: boolean;
  readonly files: Record<string, ManifestFile>;
}

const CORS_HEADERS = {
  "Access-Control-Allow-Headers": "Accept, Content-Type, Range, If-Range",
  "Access-Control-Expose-Headers":
    "Accept-Ranges, Content-Length, Content-Range, ETag",
  "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
  "Access-Control-Max-Age": "86400",
} as const;
const STATIC_ALLOWED_ORIGINS = new Set([
  "https://okou.ai",
  "https://app.vm7.ai:8443",
]);
const APP_WORKER_PREVIEW_HOST_PATTERN =
  /^(?:staging|pr-[0-9]+)-app-okou-app-preview\.vm0\.workers\.dev$/u;
const DEFAULT_ROBOTS_TXT = "User-agent: *\nDisallow: /\n";
const IMMUTABLE_DEPLOYMENT_HOST_PATTERN =
  /^dpl-([0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})$/u;

function isSubdomainOf(hostname: string, domain: string): boolean {
  return hostname.endsWith(`.${domain}`) && hostname.length > domain.length + 1;
}

function allowedCorsOrigin(origin: string | null): string | null {
  if (!origin) {
    return null;
  }
  let url: URL;
  try {
    url = new URL(origin);
  } catch {
    return null;
  }
  if (url.protocol !== "https:") {
    return null;
  }
  const normalizedOrigin = url.origin;
  if (STATIC_ALLOWED_ORIGINS.has(normalizedOrigin)) {
    return normalizedOrigin;
  }

  const hostname = url.hostname.toLowerCase();
  if (!url.port && APP_WORKER_PREVIEW_HOST_PATTERN.test(hostname)) {
    return normalizedOrigin;
  }
  if (
    isSubdomainOf(hostname, "okou.ai") ||
    isSubdomainOf(hostname, "omby.ai")
  ) {
    return normalizedOrigin;
  }
  if (isSubdomainOf(hostname, "vm7.ai") && url.port === "8443") {
    return normalizedOrigin;
  }
  return null;
}

function appendVaryOrigin(headers: Headers): void {
  const current = headers.get("Vary");
  if (!current) {
    headers.set("Vary", "Origin");
    return;
  }
  const values = current.split(",").map((value) => {
    return value.trim().toLowerCase();
  });
  if (!values.includes("origin")) {
    headers.set("Vary", `${current}, Origin`);
  }
}

function setCorsHeaders(headers: Headers, request: Request): void {
  for (const [name, value] of Object.entries(CORS_HEADERS)) {
    headers.set(name, value);
  }
  const origin = allowedCorsOrigin(request.headers.get("Origin"));
  if (origin) {
    headers.set("Access-Control-Allow-Origin", origin);
  }
  appendVaryOrigin(headers);
}

function corsResponse(response: Response, request: Request): Response {
  const headers = new Headers(response.headers);
  setCorsHeaders(headers, request);
  headers.set("X-Robots-Tag", "noindex");
  return new Response(response.body, {
    headers,
    status: response.status,
    statusText: response.statusText,
  });
}

function optionsResponse(request: Request): Response {
  const headers = new Headers();
  setCorsHeaders(headers, request);
  return new Response(null, { headers, status: 204 });
}

function paidPlanRequiredResponse(): Response {
  return new Response("Downloading this website requires a paid Okou plan.", {
    status: 402,
    headers: { "Content-Type": "text/plain; charset=utf-8" },
  });
}

function notFoundResponse(): Response {
  return new Response("Not found", {
    status: 404,
    headers: { "Cache-Control": "public, max-age=60" },
  });
}

function defaultRobotsResponse(request: Request): Response {
  return new Response(request.method === "HEAD" ? null : DEFAULT_ROBOTS_TXT, {
    status: 200,
    headers: {
      "Cache-Control": "public, max-age=3600",
      "Content-Type": "text/plain; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

function pointerNamespace(layout: StorageLayout): string {
  // Legacy pointers keep their original keys. Current pointers use a separate
  // namespace so the legacy host never discovers current content.
  return layout === "current"
    ? `sites/brands/${LAYOUT_SEGMENT.current}`
    : "sites";
}

function activePointerKey(layout: StorageLayout, publicSlug: string): string {
  return `${pointerNamespace(layout)}/${publicSlug}/active.json`;
}

function immutableDeploymentPointerKey(
  layout: StorageLayout,
  deploymentId: string,
): string {
  return `${pointerNamespace(layout)}/deployments/${deploymentId}.json`;
}

function siteSlugFromHost(
  hostname: string,
  hostDomain: string,
  previewRef?: string,
): string | null {
  const marker = previewRef ? hostedPreviewScope(previewRef).suffix : "";
  const suffix = `${marker}.${hostDomain.toLowerCase()}`;
  if (!hostname.endsWith(suffix)) {
    return null;
  }
  const slug = hostname.slice(0, -suffix.length);
  if (!/^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/u.test(slug)) {
    return null;
  }
  return slug;
}

interface HostedSiteRequestTarget {
  readonly publicSlug: string;
  readonly layouts: readonly StorageLayout[];
}

function hostedSiteRequestTarget(
  hostname: string,
  env: Env,
): HostedSiteRequestTarget | null {
  const normalizedHostname = hostname.toLowerCase();
  const candidates = [
    { layout: "legacy", hostDomain: env.HOST_DOMAIN },
    { layout: "current", hostDomain: env.OKOU_HOST_DOMAIN },
  ] as const;
  const matches = candidates.flatMap(({ layout, hostDomain }) => {
    const publicSlug = siteSlugFromHost(
      normalizedHostname,
      hostDomain,
      env.OKOU_PREVIEW_JOB_REF,
    );
    return publicSlug ? [{ layout, publicSlug }] : [];
  });
  const publicSlug = matches[0]?.publicSlug;
  if (
    !publicSlug ||
    matches.some((match) => {
      return match.publicSlug !== publicSlug;
    })
  ) {
    return null;
  }
  return {
    publicSlug,
    layouts: matches.map((match) => {
      return match.layout;
    }),
  };
}

function storedInLayout(
  value: ActiveSitePointer | HostedSiteManifest,
  layout: StorageLayout,
): boolean {
  // Persisted hosted-site R2 pointers and manifests have no drain window.
  // Objects without a layout segment belong to the legacy layout permanently;
  // see the retained-object decision in #28449.
  return (
    (value.publicBrand ?? LAYOUT_SEGMENT.legacy) === LAYOUT_SEGMENT[layout]
  );
}

interface ResolvedPointer {
  readonly layout: StorageLayout;
  readonly pointer: ActiveSitePointer;
}

async function resolvePointerInLayout(
  bucket: R2Bucket,
  layout: StorageLayout,
  publicSlug: string,
  deploymentId: string | undefined,
  registered = false,
): Promise<ResolvedPointer | null> {
  let pointer = deploymentId
    ? await readJson<ActiveSitePointer>(
        bucket,
        immutableDeploymentPointerKey(layout, deploymentId),
      )
    : null;
  if (
    pointer &&
    (pointer.deploymentId !== deploymentId || !storedInLayout(pointer, layout))
  ) {
    return null;
  }
  if (!pointer && deploymentId && registered) return null;
  if (!pointer) {
    pointer = await readJson<ActiveSitePointer>(
      bucket,
      activePointerKey(layout, publicSlug),
    );
    if (
      !pointer ||
      pointer.publicSlug !== publicSlug ||
      !storedInLayout(pointer, layout)
    ) {
      return null;
    }
  }
  return { layout, pointer };
}

function safeDecodePath(pathname: string): string | null {
  try {
    return decodeURIComponent(pathname);
  } catch {
    return null;
  }
}

function normalizeRequestPath(pathname: string): string | null {
  const decoded = safeDecodePath(pathname);
  if (!decoded || !decoded.startsWith("/") || decoded.includes("\0")) {
    return null;
  }
  if (decoded.includes("\\") || decoded.startsWith("//")) {
    return null;
  }
  const parts = decoded.split("/").filter(Boolean);
  if (
    parts.some((part) => {
      return part === "." || part === "..";
    })
  ) {
    return null;
  }
  return `/${parts.join("/")}`;
}

function looksLikeAssetPath(path: string): boolean {
  return /\.[A-Za-z0-9]+$/u.test(path) || path.startsWith("/assets/");
}

function acceptsHtml(request: Request): boolean {
  const accept = request.headers.get("accept") ?? "";
  return accept.includes("text/html") || accept.includes("*/*");
}

async function readJson<T>(bucket: R2Bucket, key: string): Promise<T | null> {
  const object = await bucket.get(key);
  if (!object) {
    return null;
  }
  const text = await new Response(object.body).text();
  return JSON.parse(text) as T;
}

function resolveFilePath(
  request: Request,
  pathname: string,
  pointer: Pick<ActiveSitePointer, "spaFallback">,
  manifest: HostedSiteManifest,
): string | null {
  const requestedPath = pathname === "/" ? "/index.html" : pathname;
  if (manifest.files[requestedPath]) {
    return requestedPath;
  }
  if (
    pointer.spaFallback &&
    acceptsHtml(request) &&
    !looksLikeAssetPath(requestedPath) &&
    manifest.files["/index.html"]
  ) {
    return "/index.html";
  }
  return null;
}

function cacheControl(file: ManifestFile): string {
  // A redeploy replaces the documents behind one address while every other
  // published path keeps its original bytes. Never reuse stored markup.
  if (isHtmlManifestFile(file)) {
    return "no-store";
  }
  if (file.immutable) {
    return "public, max-age=31536000, immutable";
  }
  return "public, max-age=3600";
}

function hostedDownloadToken(pathname: string): string | null {
  return /^\/\.okou\/download\/([a-f0-9]{48})$/u.exec(pathname)?.[1] ?? null;
}

async function serveCustomDomainIngress(
  request: Request,
  env: Env,
  execution: ExecutionContext,
  pathname: string,
  fileHost: boolean,
  target: HostedSiteRequestTarget | null,
): Promise<Response | null> {
  const url = new URL(request.url);
  if (pathname === "/.okou/domain-verification") {
    const domainId = url.searchParams.get("domainId");
    const hostname = url.searchParams.get("hostname");
    const proof = url.searchParams.get("proof");
    if (!domainId || !hostname || !proof)
      return privateResponse(notFoundResponse());
    const endpoint = new URL(
      `/api/host/custom-domain-probes/${encodeURIComponent(domainId)}`,
      env.HOSTED_SITE_API_ORIGIN,
    );
    endpoint.search = new URLSearchParams({ hostname, proof }).toString();
    const response = await fetch(endpoint, {
      cache: "no-store",
      signal: AbortSignal.any([request.signal, AbortSignal.timeout(3000)]),
    });
    if (response.status !== 200)
      throw new Error("Custom domain probe is unavailable");
    return new Response(await response.text(), {
      headers: {
        "Content-Type": "application/json",
        [HOSTED_DOMAIN_PROBE_HEADER]: "1",
        "Cache-Control": "no-store",
        "Referrer-Policy": "no-referrer",
      },
    });
  }
  if (!fileHost && !target) {
    const endpoint = new URL(
      `/api/host/custom-domains/${encodeURIComponent(url.hostname)}`,
      env.HOSTED_SITE_API_ORIGIN,
    );
    const response = await fetch(endpoint, {
      cache: "no-store",
      signal: AbortSignal.any([request.signal, AbortSignal.timeout(3000)]),
    });
    if (response.status !== 200)
      throw new Error("Custom domain authority is unavailable");
    const binding = hostContract.resolveCustomDomain.responses[200].parse(
      await response.json(),
    );
    if (!binding) return privateResponse(notFoundResponse());
    return serveLegacyHostedSite(
      request,
      env,
      execution,
      pathname,
      { publicSlug: binding.publicSlug, layouts: ["current"] },
      undefined,
      { ...binding, hostname: url.hostname },
    );
  }
  return null;
}

async function serveHostedSite(
  request: Request,
  env: Env,
  execution: ExecutionContext,
): Promise<Response> {
  const url = new URL(request.url);
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response("Method not allowed", {
      status: 405,
      headers: { Allow: "GET, HEAD, OPTIONS" },
    });
  }

  const pathname = normalizeRequestPath(url.pathname);
  if (!pathname) return new Response("Bad path", { status: 400 });
  if (!env.HOSTED_SITE_API_ORIGIN)
    throw new Error("Hosted site authority is unavailable");
  const download = hostedDownloadToken(pathname);
  if (download) return serveHostedDownload(request, env, download);
  const fileHost = url.hostname === env.PUBLIC_ARTIFACT_HOST;
  const target = hostedSiteRequestTarget(url.hostname, env);
  const custom = await serveCustomDomainIngress(
    request,
    env,
    execution,
    pathname,
    fileHost,
    target,
  );
  if (custom) return custom;
  // Previously emitted share links survive the URL change. Keep this reader
  // until #32492 verifies that no retained pre-registry share links need it.
  const shared = target
    ? /^sh-([a-f0-9]{32})-([a-f0-9]{24})$/u.exec(target.publicSlug)
    : null;
  if (shared?.[1] && shared[2]) {
    const hash = shared[1];
    const id = `${hash.slice(0, 8)}-${hash.slice(8, 12)}-${hash.slice(12, 16)}-${hash.slice(16, 20)}-${hash.slice(20)}`;
    const artifact = await readPublicShare(env, target!.layouts, id, shared[2]);
    if (artifact instanceof Response) return artifact;
    if (artifact)
      return serveAuthorizedArtifact(
        request,
        env,
        pathname,
        artifact,
        execution,
      );
  }
  const previewToken =
    !fileHost && target
      ? /^p[vs]-([a-f0-9]{48})$/u.exec(target.publicSlug)?.[1]
      : undefined;
  if (previewToken && target) {
    const preview = await servePrivatePreview(
      request,
      env,
      target,
      pathname,
      previewToken,
    );
    if (preview) {
      return preview;
    }
  }

  return serveArtifactDelivery(
    request,
    env,
    pathname,
    target,
    fileHost,
    execution,
  );
}

/** File aliases are immutable; HTML aliases can move from snapshots to site pointers. */
async function readDeliveryRecord(
  request: Request,
  bucket: R2Bucket,
  key: string,
  targetKind: "file" | "html",
  execution: ExecutionContext,
): Promise<ArtifactDeliveryRecord | null> {
  // Never consult old HTML registry entries: a warm pre-migration cache must
  // not keep a named site bound to its former snapshot for another day.
  const cache =
    targetKind === "file" ? await caches.open("artifact-delivery-v1") : null;
  const cacheKey = new Request(
    new URL(`/__artifact-delivery/${encodeURIComponent(key)}`, request.url),
  );
  const cached = await cache?.match(cacheKey);
  if (cached) {
    const record = artifactDeliveryRecordSchema.parse(await cached.json());
    // Publication and thread records recheck their policy before content.
    // Legacy files have no policy, so their registry key is the revocation
    // authority. A warm alias must not reach the one-year content cache after
    // that key has been removed.
    if (record.kind === "legacy-file" && !(await bucket.head(key))) {
      return null;
    }
    return record;
  }
  const object = await bucket.get(key);
  if (!object) return null;
  const record = artifactDeliveryRecordSchema.parse(
    await new Response(object.body).json(),
  );
  if (cache) {
    execution.waitUntil(
      cache.put(
        cacheKey,
        new Response(JSON.stringify(record), {
          headers: {
            "Content-Type": "application/json",
            "Cache-Control": "public, max-age=86400",
          },
        }),
      ),
    );
  }
  return record;
}

function artifactFileAlias(
  pathname: string,
  hostname: string | undefined,
): string {
  // The live a.okou.io rewrite adds /artifacts before Workers run. Keep old
  // links available while routing moves to this Worker; #32492 can remove this
  // normalization once that Cloudflare rule is disabled and rollback excludes it.
  const prefix = "/artifacts/";
  if (hostname === "a.okou.io" && pathname.startsWith(prefix))
    return pathname.slice(prefix.length);
  return pathname.slice(1);
}

async function serveGrantedArtifactDelivery(
  request: Request,
  env: Env,
  delivery: {
    readonly record: Extract<
      ArtifactDeliveryRecord,
      { kind: "publication" | "thread-resource" }
    >;
    readonly pathname: string;
    readonly fileHost: boolean;
  },
  execution: ExecutionContext,
): Promise<Response> {
  const { record, pathname, fileHost } = delivery;
  if ((record.targetKind === "file") !== fileHost)
    return privateResponse(notFoundResponse());
  // The legacy one-year cache rule excludes only canonical share paths.
  // Decoding or trimming a different path must not expose share bytes there.
  if (
    fileHost &&
    !isArtifactDeliveryFilePath(
      `/${artifactFileAlias(new URL(request.url).pathname, env.PUBLIC_ARTIFACT_HOST)}`,
    )
  )
    return privateResponse(notFoundResponse());
  const artifact =
    record.kind === "thread-resource"
      ? await readSharedThreadResource(env, record)
      : await readPublicShare(
          env,
          [layoutOfSegment(record.publicBrand)],
          record.shareId,
          record.publicToken,
        );
  if (artifact instanceof Response) return artifact;
  if (!artifact || artifact.target.kind !== record.targetKind)
    return privateResponse(notFoundResponse());
  const response = await serveAuthorizedArtifact(
    request,
    env,
    fileHost ? "/" : pathname,
    artifact,
    execution,
  );
  if (
    record.kind === "thread-resource" &&
    artifact.target.kind === "file" &&
    response.ok &&
    !response.headers.get("Content-Type")?.toLowerCase().startsWith("text/html")
  )
    response.headers.set("Cache-Control", "private, no-store");
  return response;
}

async function serveArtifactDelivery(
  request: Request,
  env: Env,
  pathname: string,
  target: HostedSiteRequestTarget | null,
  fileHost: boolean,
  execution: ExecutionContext,
): Promise<Response> {
  // One file hostname serves every layout, so file aliases share a namespace.
  const layouts = fileHost ? [null] : target!.layouts;
  const alias = fileHost
    ? artifactFileAlias(pathname, env.PUBLIC_ARTIFACT_HOST)
    : target!.publicSlug;
  const records = await Promise.all(
    layouts.map(async (layout) => {
      const record = await readDeliveryRecord(
        request,
        env.HOSTED_SITES_BUCKET,
        artifactDeliveryKey(
          layout && LAYOUT_SEGMENT[layout],
          fileHost ? "file" : "html",
          alias,
        ),
        fileHost ? "file" : "html",
        execution,
      );
      if (!record) return null;
      if (layout !== null && layoutOfSegment(record.publicBrand) !== layout)
        throw new Error("Artifact delivery layout mismatch");
      return record;
    }),
  );
  const registered = records.filter(
    (record): record is ArtifactDeliveryRecord => {
      return record !== null;
    },
  );
  if (registered.length > 1) return privateResponse(notFoundResponse());
  const record = registered[0];
  if (record?.kind === "publication" || record?.kind === "thread-resource") {
    return await serveGrantedArtifactDelivery(
      request,
      env,
      { record, pathname, fileHost },
      execution,
    );
  }
  if (fileHost) {
    if (record?.kind !== "legacy-file" || !env.PUBLIC_ARTIFACTS_BUCKET)
      return privateResponse(notFoundResponse());
    return serveLegacyArtifactFile(
      request,
      env,
      env.PUBLIC_ARTIFACTS_BUCKET,
      record,
      execution,
    );
  }
  if (!target) return notFoundResponse();
  if (record && record.kind !== "legacy-site")
    return privateResponse(notFoundResponse());

  return serveLegacyHostedSite(
    request,
    env,
    execution,
    pathname,
    target,
    record,
  );
}

async function serveLegacyArtifactFile(
  request: Request,
  env: Env,
  bucket: R2Bucket,
  file: Extract<ArtifactDeliveryRecord, { kind: "legacy-file" }>,
  execution: ExecutionContext,
): Promise<Response> {
  if (new URL(request.url).searchParams.has("thumbnail")) {
    const response = await serveArtifactThumbnail(request, {
      sourceKey: `public:${file.key}`,
      images: env.IMAGES,
      readSource: () => {
        return serveArtifactFile(new Request(request.url), bucket, file);
      },
      waitUntil: (promise) => {
        return execution.waitUntil(promise);
      },
    });
    return artifactFileResponse(response);
  }
  const cache = (caches as CacheStorage & { readonly default: Cache }).default;
  const key = new Request(request.url);
  const ranged = request.headers.has("Range");
  const cached = ranged ? undefined : await cache.match(key);
  if (cached)
    return artifactFileResponse(
      new Response(request.method === "HEAD" ? null : cached.body, {
        status: cached.status,
        headers: [...cached.headers],
      }),
    );

  const response = artifactFileResponse(
    await serveArtifactFile(request, bucket, file),
  );
  if (request.method === "GET" && response.status === 200 && !ranged)
    execution.waitUntil(cache.put(key, response.clone()));
  return response;
}

async function registrationComplete(
  bucket: R2Bucket,
  layout: StorageLayout,
): Promise<boolean> {
  const object = await bucket.get(
    artifactDeliveryRegistrationKey(LAYOUT_SEGMENT[layout]),
  );
  if (!object) return false;
  const marker: unknown = await new Response(object.body).json();
  if (
    !marker ||
    typeof marker !== "object" ||
    !("version" in marker) ||
    marker.version !== 1 ||
    !("complete" in marker) ||
    marker.complete !== true
  ) {
    throw new Error("Invalid artifact registration marker");
  }
  return true;
}

interface CustomDomainBinding {
  readonly hostname: string;
  readonly siteId: string;
  readonly revision: string;
}

async function resolveSitePointer(
  request: Request,
  env: Env,
  target: HostedSiteRequestTarget,
  record: Extract<ArtifactDeliveryRecord, { kind: "legacy-site" }> | undefined,
  customBinding?: CustomDomainBinding,
): Promise<ResolvedPointer | null> {
  const deploymentId = IMMUTABLE_DEPLOYMENT_HOST_PATTERN.exec(
    target.publicSlug,
  )?.[1];
  let pointerLayouts = customBinding ? [] : target.layouts;
  if (!record && !customBinding) {
    // Existing public aliases predate the delivery registry. Remove this
    // compatibility read after #32492 verifies registration for every layout
    // and old API writers have drained; the completion marker closes it now.
    const completed = await Promise.all(
      target.layouts.map((layout) => {
        return registrationComplete(env.HOSTED_SITES_BUCKET, layout);
      }),
    );
    pointerLayouts = target.layouts.filter((_, index) => {
      return !completed[index];
    });
  }
  const pointers = (
    await Promise.all(
      pointerLayouts.map((layout) => {
        if (record?.kind === "legacy-site") {
          if (layoutOfSegment(record.publicBrand) !== layout)
            return Promise.resolve(null);
          const expectedKey = deploymentId
            ? immutableDeploymentPointerKey(layout, deploymentId)
            : activePointerKey(layout, target.publicSlug);
          if (record.pointerKey !== expectedKey)
            throw new Error("Legacy artifact pointer mismatch");
        }
        return resolvePointerInLayout(
          env.HOSTED_SITES_BUCKET,
          layout,
          target.publicSlug,
          deploymentId,
          record?.kind === "legacy-site",
        );
      }),
    )
  ).filter((pointer): pointer is ResolvedPointer => {
    return pointer !== null;
  });
  return pointers.length === 1
    ? pointers[0]!
    : pointers.length === 0
      ? await resolveCurrentSiteAlias(request, env, target)
      : null;
}

async function serveLegacyHostedSite(
  request: Request,
  env: Env,
  execution: ExecutionContext,
  pathname: string,
  target: HostedSiteRequestTarget,
  record: Extract<ArtifactDeliveryRecord, { kind: "legacy-site" }> | undefined,
  customBinding?: CustomDomainBinding,
): Promise<Response> {
  let resolved = await resolveSitePointer(
    request,
    env,
    target,
    record,
    customBinding,
  );
  if (!resolved) return privateResponse(notFoundResponse());
  const enableAssets = siteAssetsEnabled(env, pathname);
  if (enableAssets) {
    const asset = await serveGrantedSiteAsset(
      request,
      env,
      execution,
      pathname,
      resolved,
      customBinding,
    );
    if (asset) return asset;
  }
  let authorization = await authorizeHostedSiteDelivery(
    request,
    env,
    target.publicSlug,
    resolved.pointer,
    resolved.layout,
    customBinding,
  );
  if (authorization.response?.status === 404) {
    // An old pointer can survive a rename or alias reassignment.
    resolved = await resolveCurrentSiteAlias(request, env, target);
    if (!resolved) return privateResponse(notFoundResponse());
    authorization = await authorizeHostedSiteDelivery(
      request,
      env,
      target.publicSlug,
      resolved.pointer,
      resolved.layout,
      customBinding,
    );
  }
  if (authorization.response) return authorization.response;
  const { headers: authHeaders, presentation } = authorization;
  const { pointer } = resolved;
  const manifest = await readSiteManifest(request, env, execution, resolved);
  if (!manifest) return privateResponse(notFoundResponse());

  if (isSiteDownloadPath(pathname)) {
    if (!presentation) return privateResponse(notFoundResponse());
    if (!presentation.downloadAllowed)
      return privateResponse(paidPlanRequiredResponse());
    return withSiteAuthHeaders(
      await siteDownloadResponse(
        request,
        {
          deploymentId: pointer.deploymentId,
          siteUrl: presentation.siteUrl,
          files: Object.values(manifest.files),
        },
        (path) => {
          return serveManifestFile(request, env, path, pointer, manifest);
        },
      ),
      authHeaders,
    );
  }

  const filePath = resolveFilePath(request, pathname, pointer, manifest);
  const file = filePath && manifest.files[filePath];
  const grantExpiresAt = authorization.checkedAt + SITE_ASSET_GRANT_MS;
  let response: Response;
  if (enableAssets && file && !isHtmlManifestFile(file)) {
    response = await deliverSiteAsset(
      request,
      env,
      execution,
      file,
      pointer,
      manifest,
      authHeaders,
      grantExpiresAt,
    );
  } else {
    const original = await serveManifestFile(
      request,
      env,
      pathname,
      pointer,
      manifest,
    );
    response = withSiteAuthHeaders(
      await withSiteBanner(
        request,
        // Only the inner page needs the publisher HTML and its social metadata.
        usesSiteViewport(request, presentation)
          ? original
          : await withArtifactOg(
              request,
              original,
              env.ARTIFACT_OG_API_ORIGIN,
              {
                kind: "host",
                id: manifest.deploymentId,
              },
            ),
        presentation,
        env.HOSTED_SITE_AUTH_URL,
        pointer.siteId,
      ),
      authHeaders,
    );
  }
  if (enableAssets && file && canReuseAssetResponse(response)) {
    await setSiteAssetGrant(
      response.headers,
      request,
      env,
      assetGrantScope(resolved, customBinding),
      authorization.session,
      grantExpiresAt,
    );
  }
  return response;
}

function siteAssetsEnabled(env: Env, pathname: string) {
  return (
    !!env.HOSTED_SITE_ASSET_GRANT_KEY &&
    pathname !== "/.okou" &&
    !pathname.startsWith("/.okou/")
  );
}

function canReuseAssetResponse(response: Response) {
  return response.ok || response.status === 304;
}

async function serveGrantedSiteAsset(
  request: Request,
  env: Env,
  execution: ExecutionContext,
  pathname: string,
  resolved: ResolvedPointer,
  customBinding?: CustomDomainBinding,
) {
  if (
    pathname === "/" ||
    (customBinding && customBinding.siteId !== resolved.pointer.siteId)
  )
    return null;
  const grant = await readSiteAssetGrant(
    request,
    env,
    assetGrantScope(resolved, customBinding),
  );
  if (!grant) return null;
  const manifest = await readSiteManifest(request, env, execution, resolved);
  // Only an exact non-document member can reuse admission. HTML and SPA
  // fallbacks always take the live path, regardless of browser request headers.
  const file = manifest?.files[pathname];
  if (
    !manifest ||
    !file ||
    isHtmlManifestFile(file) ||
    Date.now() >= grant.expiresAt
  )
    return null;
  return deliverSiteAsset(
    request,
    env,
    execution,
    file,
    resolved.pointer,
    manifest,
    siteAccessHeaders(grant.session),
    grant.expiresAt,
  );
}

function assetGrantScope(
  { layout, pointer }: ResolvedPointer,
  binding?: CustomDomainBinding,
) {
  return JSON.stringify([
    layout,
    pointer.siteId,
    pointer.deploymentId,
    pointer.publicSlug,
    pointer.prefix,
    pointer.manifestKey,
    binding?.revision,
  ]);
}

async function readSiteManifest(
  request: Request,
  env: Env,
  execution: ExecutionContext,
  { pointer, layout }: ResolvedPointer,
) {
  const entry = env.HOSTED_SITE_ASSET_GRANT_KEY
    ? await siteByteCache(
        request,
        [pointer.siteId, pointer.deploymentId, "manifest", pointer.manifestKey],
        execution,
      )
    : undefined;
  const manifest = entry?.response
    ? ((await entry.response.json()) as HostedSiteManifest)
    : await readJson<HostedSiteManifest>(
        env.HOSTED_SITES_BUCKET,
        pointer.manifestKey,
      );
  if (!manifest || !matchesHostedManifest(manifest, pointer, layout))
    return null;
  if (manifest.immutableContent && entry && !entry.response)
    entry.store(Response.json(manifest));
  return manifest;
}

async function deliverSiteAsset(
  request: Request,
  env: Env,
  execution: ExecutionContext,
  file: ManifestFile,
  pointer: ActiveSitePointer,
  manifest: HostedSiteManifest,
  headers: Headers,
  grantExpiresAt: number,
) {
  const response = await serveSiteAsset(
    request,
    pointer.siteId,
    pointer.deploymentId,
    file.path,
    manifest.immutableContent === true,
    () => {
      return serveManifestFile(request, env, file.path, pointer, manifest);
    },
    execution,
  );
  if (!canReuseAssetResponse(response))
    return withSiteAuthHeaders(response, headers);
  if (!manifest.immutableContent || isMutableHostedSitePath(file))
    return withSiteAuthHeaders(response, headers, "private, no-cache");

  const now = Date.now();
  const remaining = Math.max(0, Math.floor((grantExpiresAt - now) / 1000));
  const output = withSiteAuthHeaders(
    response,
    headers,
    `private, max-age=${remaining}, must-revalidate`,
  );
  // The browser's freshness starts with this authorized response. The edge
  // byte entry may already be older than the grant's entire remaining life.
  output.headers.delete("Age");
  output.headers.set("Date", new Date(now).toUTCString());
  return output;
}

function matchesHostedManifest(
  manifest: HostedSiteManifest,
  pointer: ActiveSitePointer,
  layout: StorageLayout,
): boolean {
  return (
    manifest.access === undefined &&
    manifest.version === 1 &&
    pointer.version === 1 &&
    pointer.prefix.startsWith("sites/") &&
    manifest.deploymentId === pointer.deploymentId &&
    manifest.siteId === pointer.siteId &&
    storedInLayout(manifest, layout)
  );
}

/** Renames change SQL routing without rewriting immutable publication bytes. */
async function resolveCurrentSiteAlias(
  request: Request,
  env: Env,
  target: HostedSiteRequestTarget,
): Promise<ResolvedPointer | null> {
  if (
    !env.HOSTED_SITE_API_ORIGIN ||
    IMMUTABLE_DEPLOYMENT_HOST_PATTERN.test(target.publicSlug)
  )
    return null;
  const resolved = await Promise.all(
    target.layouts.map(async (layout) => {
      const url = new URL(
        `/api/host/aliases/${encodeURIComponent(target.publicSlug)}`,
        env.HOSTED_SITE_API_ORIGIN,
      );
      url.searchParams.set("publicBrand", LAYOUT_SEGMENT[layout]);
      const response = await fetch(url, {
        cache: "no-store",
        signal: AbortSignal.any([request.signal, AbortSignal.timeout(3_000)]),
      });
      if (response.status !== 200)
        throw new Error("Hosted website address resolution is unavailable");
      const { pointer } = hostContract.resolveAlias.responses[200].parse(
        await response.json(),
      );
      return pointer && storedInLayout(pointer, layout)
        ? { layout, pointer }
        : null;
    }),
  );
  const matches = resolved.filter((value): value is ResolvedPointer => {
    return value !== null;
  });
  return matches.length === 1 ? matches[0]! : null;
}

async function authorizeHostedSiteDelivery(
  request: Request,
  env: Env,
  alias: string,
  pointer: ActiveSitePointer,
  layout: StorageLayout,
  customBinding?: CustomDomainBinding,
) {
  const url = new URL(
    `/api/host/delivery/${encodeURIComponent(pointer.siteId)}/${encodeURIComponent(pointer.deploymentId)}`,
    env.HOSTED_SITE_API_ORIGIN,
  );
  url.search = new URLSearchParams({
    alias,
    publicSlug: pointer.publicSlug,
    publicBrand: LAYOUT_SEGMENT[layout],
    prefix: pointer.prefix,
    manifestKey: pointer.manifestKey,
  }).toString();
  if (
    layout === "current" &&
    (standaloneSiteDocument(request) ||
      isSiteDownloadPath(new URL(request.url).pathname))
  )
    url.searchParams.set("presentation", "banner");
  if (customBinding) {
    if (customBinding.siteId !== pointer.siteId)
      return {
        response: privateResponse(notFoundResponse()),
        headers: new Headers(),
      };
    url.searchParams.set("hostname", customBinding.hostname);
    url.searchParams.set("bindingRevision", customBinding.revision);
  }
  const pathname = normalizeRequestPath(new URL(request.url).pathname);
  const assetRenewal =
    pathname &&
    siteAssetsEnabled(env, pathname) &&
    looksLikeAssetPath(pathname) &&
    !/\.x?html?$/iu.test(pathname) &&
    !standaloneSiteDocument(request);
  return authorizeSiteRequest(
    request,
    customBinding ? { ...env, customHostname: customBinding.hostname } : env,
    url,
    assetRenewal ? "asset-renewal" : "delivery",
  );
}

async function serveHostedDownload(
  request: Request,
  env: Env,
  token: string,
): Promise<Response> {
  if (!env.HOSTED_SITE_API_ORIGIN)
    throw new Error("Hosted site authority is unavailable");
  const url = new URL(request.url);
  const target = hostedSiteRequestTarget(url.hostname, env);
  const deploymentId =
    target && IMMUTABLE_DEPLOYMENT_HOST_PATTERN.exec(target.publicSlug)?.[1];
  const path = url.searchParams.get("path");
  if (!target || !deploymentId || !path)
    return privateResponse(notFoundResponse());
  const grant = await readOwnerDownloadGrant(env.HOSTED_SITES_BUCKET, token);
  if (
    grant &&
    !target.layouts.some((layout) => {
      return LAYOUT_SEGMENT[layout] === grant.publicBrand;
    })
  )
    return privateResponse(notFoundResponse());
  const file = grant
    ? ownerDownloadFile(grant, deploymentId, path)
    : await authorizeHostedDownload(request, env, token, deploymentId, path);
  if (!file) return privateResponse(notFoundResponse());
  const object = await env.HOSTED_SITES_BUCKET.get(file.key);
  if (!object || object.size !== file.size)
    return privateResponse(notFoundResponse());
  const filename = encodeURIComponent(
    path.slice(path.lastIndexOf("/") + 1),
  ).replace(/[!'()*]/gu, (character) => {
    return `%${character.charCodeAt(0).toString(16).toUpperCase()}`;
  });
  return new Response(request.method === "HEAD" ? null : object.body, {
    headers: {
      "Content-Type": file.contentType,
      "Content-Length": String(file.size),
      "Content-Disposition": `attachment; filename*=UTF-8''${filename}`,
      "Cache-Control": "private, no-store",
      "Referrer-Policy": "no-referrer",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

async function authorizeHostedDownload(
  request: Request,
  env: Env,
  token: string,
  deploymentId: string,
  path: string,
) {
  if (!env.HOSTED_SITE_API_ORIGIN)
    throw new Error("Hosted site authority is unavailable");
  const endpoint = new URL(
    `/api/host/downloads/${token}`,
    env.HOSTED_SITE_API_ORIGIN,
  );
  endpoint.search = new URLSearchParams({ deploymentId, path }).toString();
  const authority = await fetch(endpoint, {
    cache: "no-store",
    signal: AbortSignal.any([request.signal, AbortSignal.timeout(3000)]),
  });
  if (authority.status !== 200)
    throw new Error("Hosted site download authority is unavailable");
  const { file } = hostedSiteDownloadAuthorizationSchema.parse(
    await authority.json(),
  );
  return file;
}

async function serveManifestFile(
  request: Request,
  env: Env,
  pathname: string,
  pointer: Pick<ActiveSitePointer, "prefix" | "spaFallback">,
  manifest: HostedSiteManifest,
): Promise<Response> {
  if (pathname === "/robots.txt" && !manifest.files["/robots.txt"]) {
    return defaultRobotsResponse(request);
  }

  const filePath = resolveFilePath(request, pathname, pointer, manifest);
  if (!filePath) {
    return notFoundResponse();
  }

  const file = manifest.files[filePath];
  if (!file) {
    return notFoundResponse();
  }

  const object = await env.HOSTED_SITES_BUCKET.get(
    `${pointer.prefix}${filePath}`,
  );
  if (!object) {
    return notFoundResponse();
  }

  const headers = new Headers();
  // Upload checksums bind bytes, but not arbitrary object metadata such as
  // Content-Encoding. Immutable delivery uses server-owned manifest headers.
  if (!manifest.immutableContent) {
    object.writeHttpMetadata(headers);
  }
  headers.set("Content-Type", file.contentType);
  headers.set("Content-Length", String(object.size));
  headers.set("Cache-Control", cacheControl(file));
  headers.set("ETag", object.httpEtag);
  headers.set("X-Content-Type-Options", "nosniff");

  return new Response(request.method === "HEAD" ? null : object.body, {
    status: 200,
    headers,
  });
}

async function artifactFileRange(
  request: Request,
  bucket: R2Bucket,
  key: string,
): Promise<{ offset: number; length: number } | Response | undefined> {
  let range: { offset: number; length: number } | undefined;
  const requested =
    request.method === "GET" ? request.headers.get("Range") : null;
  if (requested) {
    const head = await bucket.head(key);
    if (!head) return notFoundResponse();
    const ifRange = request.headers.get("If-Range");
    const match = /^bytes=(\d*)-(\d*)$/u.exec(requested);
    // HTTP permits ignoring malformed/multipart ranges and stale If-Range.
    if (match && (!ifRange || ifRange === head.httpEtag)) {
      const start = match[1]
        ? Number(match[1])
        : Math.max(0, head.size - Number(match[2]));
      const end =
        match[1] && match[2]
          ? Math.min(Number(match[2]), head.size - 1)
          : head.size - 1;
      if (
        (!match[1] && !match[2]) ||
        !Number.isSafeInteger(start) ||
        !Number.isSafeInteger(end) ||
        start > end ||
        start >= head.size
      ) {
        return new Response(null, {
          status: 416,
          headers: {
            "Content-Range": `bytes */${head.size}`,
            "Accept-Ranges": "bytes",
          },
        });
      }
      range = { offset: start, length: end - start + 1 };
    }
  }
  return range;
}

async function serveArtifactFile(
  request: Request,
  bucket: R2Bucket,
  file: {
    readonly key: string;
    readonly filename: string;
    readonly contentType: string;
  },
): Promise<Response> {
  const range = await artifactFileRange(request, bucket, file.key);
  if (range instanceof Response) return range;
  const object = await bucket.get(file.key, range ? { range } : undefined);
  if (!object) return notFoundResponse();
  const headers = new Headers();
  object.writeHttpMetadata(headers);
  headers.set("Content-Type", file.contentType);
  headers.set("Content-Length", String(range?.length ?? object.size));
  headers.set("Accept-Ranges", "bytes");
  headers.set("ETag", object.httpEtag);
  headers.set("X-Content-Type-Options", "nosniff");
  if (range)
    headers.set(
      "Content-Range",
      `bytes ${range.offset}-${range.offset + range.length - 1}/${object.size}`,
    );
  return new Response(request.method === "HEAD" ? null : object.body, {
    status: range ? 206 : 200,
    headers,
  });
}

interface PrivatePreviewGrant {
  readonly snapshotId?: string;
  // Legacy credentials stay uncached until #35240 seals old content and old
  // writers/grants leave serving. Uploadable manifests cannot assert this.
  readonly immutableContent?: true;
  readonly version: 1 | 2;
  /** Stored layout segment; must match the layout the grant was read from. */
  readonly publicBrand: LayoutSegment;
  readonly deploymentId: string;
  readonly expiresAt: string;
}

function privateResponse(
  response: Response,
  immutableContent = false,
): Response {
  const headers = new Headers(response.headers);
  // HTML documents follow their site's newest publication under one address,
  // so they are always fetched even behind a long-lived credential.
  const html = response.headers
    .get("Content-Type")
    ?.toLowerCase()
    .startsWith("text/html");
  headers.set(
    "Cache-Control",
    immutableContent && response.ok && !html
      ? PRIVATE_ARTIFACT_CACHE_CONTROL
      : PRIVATE_NO_STORE_CACHE_CONTROL,
  );
  // Let this isolated origin identify its own CSS/JS/image requests to the
  // hosted-site WAF. Cross-origin requests must not disclose preview tokens.
  headers.set("Referrer-Policy", "same-origin");
  // Generated code receives only its own short-lived origin, never app cookies.
  // Prevent service workers from bypassing the network authorization expiry.
  headers.set(
    "Content-Security-Policy",
    "sandbox allow-scripts allow-same-origin allow-forms allow-popups allow-downloads; worker-src 'none'",
  );
  return new Response(response.body, { status: response.status, headers });
}

/** Normalize object metadata and old cached headers at the file boundary. */
function artifactFileResponse(response: Response): Response {
  const result = privateResponse(response);
  if (/html|svg|xml/iu.test(result.headers.get("Content-Type") ?? ""))
    result.headers.delete("Content-Disposition");
  return result;
}

function privatePreviewPrefix(
  deploymentId: string,
  snapshotId: string | undefined,
  layout: StorageLayout,
  shared: boolean,
): string | null {
  if (!shared)
    return snapshotId === undefined
      ? `private-sites/${LAYOUT_SEGMENT[layout]}/${deploymentId}`
      : null;
  if (
    !snapshotId ||
    !IMMUTABLE_DEPLOYMENT_HOST_PATTERN.test(`dpl-${snapshotId}`)
  )
    return null;
  return `shared-artifacts/${LAYOUT_SEGMENT[layout]}/${snapshotId}/${deploymentId}`;
}

async function servePreviewCapability(
  request: Request,
  env: Env,
  pathname: string,
  grant: unknown,
  layout: StorageLayout,
  shared: boolean,
): Promise<Response> {
  const parsed = hostedSitePreviewGrantSchema.safeParse(grant);
  if (!parsed.success || shared || layout !== "current")
    return privateResponse(notFoundResponse());
  const preview = parsed.data;
  const expiresAt = Date.parse(preview.expiresAt);
  if (expiresAt <= Date.now()) return privateResponse(notFoundResponse());
  const manifest = await readJson<HostedSiteManifest>(
    env.HOSTED_SITES_BUCKET,
    `${preview.prefix}/manifest.json`,
  );
  if (
    !manifest ||
    manifest.siteId !== preview.siteId ||
    manifest.deploymentId !== preview.deploymentId ||
    manifest.publicBrand !== preview.publicBrand
  )
    return privateResponse(notFoundResponse());
  // This resource capability follows private-artifact expiry semantics. It
  // never conveys a primary session or depends on third-party cookies.
  const response = await serveManifestFile(
    request,
    env,
    pathname,
    { prefix: preview.prefix, spaFallback: manifest.spaFallback },
    manifest,
  );
  if (expiresAt <= Date.now()) return privateResponse(notFoundResponse());
  return privateResponse(response, preview.immutableContent === true);
}

async function servePrivatePreview(
  request: Request,
  env: Env,
  target: HostedSiteRequestTarget,
  pathname: string,
  token: string,
): Promise<Response | null> {
  const shared = target.publicSlug.startsWith("ps-");
  const grants = (
    await Promise.all(
      target.layouts.map(async (layout) => {
        const object = await env.HOSTED_SITES_BUCKET.get(
          `${shared ? "shared-previews" : "private-previews"}/${LAYOUT_SEGMENT[layout]}/${token}.json`,
        );
        if (!object) {
          return null;
        }
        const text = await new Response(object.body).text();
        let grant: Partial<PrivatePreviewGrant> | null;
        try {
          grant = JSON.parse(text) as Partial<PrivatePreviewGrant> | null;
        } catch (error) {
          if (!(error instanceof SyntaxError)) {
            throw error;
          }
          grant = null;
        }
        return { grant, layout };
      }),
    )
  ).filter((entry) => {
    return entry !== null;
  });
  // Keep any historical public alias with this shape reachable. No private
  // manifest is ever served by the legacy public-pointer path below.
  if (grants.length === 0) {
    return null;
  }
  const entry = grants[0];
  if (grants.length !== 1 || !entry) {
    return privateResponse(notFoundResponse());
  }
  const { grant, layout } = entry;
  if (
    !grant ||
    typeof grant !== "object" ||
    typeof grant.expiresAt !== "string"
  ) {
    return privateResponse(notFoundResponse());
  }
  if (grant.version === 2)
    return servePreviewCapability(
      request,
      env,
      pathname,
      grant,
      layout,
      shared,
    );
  const expiresAt = Date.parse(grant.expiresAt);
  if (
    grant.version !== 1 ||
    grant.publicBrand !== LAYOUT_SEGMENT[layout] ||
    typeof grant.deploymentId !== "string" ||
    !IMMUTABLE_DEPLOYMENT_HOST_PATTERN.test(`dpl-${grant.deploymentId}`) ||
    !Number.isFinite(expiresAt) ||
    expiresAt <= Date.now()
  ) {
    return privateResponse(notFoundResponse());
  }
  const prefix = privatePreviewPrefix(
    grant.deploymentId,
    grant.snapshotId,
    layout,
    shared,
  );
  if (!prefix) return privateResponse(notFoundResponse());
  const manifest = await readJson<HostedSiteManifest>(
    env.HOSTED_SITES_BUCKET,
    `${prefix}/manifest.json`,
  );
  if (
    !manifest ||
    manifest.access !== "owner-private-v1" ||
    manifest.deploymentId !== grant.deploymentId ||
    manifest.publicBrand !== LAYOUT_SEGMENT[layout]
  ) {
    return privateResponse(notFoundResponse());
  }
  return withHostedSiteAccess(request, env, manifest.siteId, async () => {
    // Authorize every network request before reading content. Browser caching
    // matches files only when the bytes cannot change under this credential.
    const response = await serveManifestFile(
      request,
      env,
      pathname,
      { prefix, spaFallback: manifest.spaFallback },
      manifest,
    );
    if (expiresAt <= Date.now()) {
      return privateResponse(notFoundResponse());
    }
    return privateResponse(response, shared || grant.immutableContent === true);
  });
}

/** An authorized artifact target and the storage layout of its content. */
interface AuthorizedArtifact {
  readonly layout: StorageLayout;
  readonly target: ArtifactSharePolicy["target"];
  readonly ogTarget: ArtifactOgTarget;
}

async function readPublicShare(
  env: Env,
  layouts: readonly StorageLayout[],
  id: string,
  token: string,
): Promise<AuthorizedArtifact | Response | null> {
  const denied = () => {
    return privateResponse(notFoundResponse());
  };
  const records: (ArtifactSharePolicy & { readonly layout: StorageLayout })[] =
    [];
  try {
    for (const layout of layouts) {
      const object = await env.HOSTED_SITES_BUCKET.get(
        `artifact-shares/${LAYOUT_SEGMENT[layout]}/${id}.json`,
      );
      if (!object) continue;
      const parsed = artifactSharePolicySchema.safeParse(
        await new Response(object.body).json(),
      );
      if (
        !parsed.success ||
        parsed.data.shareId !== id ||
        parsed.data.publicBrand !== LAYOUT_SEGMENT[layout]
      )
        return denied();
      records.push({ ...parsed.data, layout });
    }
  } catch {
    // Unavailable authorization state never falls through to cached bytes.
    return new Response("Artifact unavailable", {
      status: 503,
      headers: { "Cache-Control": PRIVATE_NO_STORE_CACHE_CONTROL },
    });
  }
  if (records.length === 0) return null;
  const policy = records[0];
  if (
    records.length !== 1 ||
    !policy ||
    policy.status !== "active" ||
    policy.audience !== "public" ||
    policy.publicToken !== token
  )
    return denied();
  return {
    layout: policy.layout,
    target: policy.target,
    ogTarget: { kind: "reference", id: policy.shareId.replaceAll("-", "") },
  };
}

/** Callers must read current authorization before every content-cache hit. */
async function readSharedThreadResource(
  env: Env,
  record: Extract<ArtifactDeliveryRecord, { kind: "thread-resource" }>,
): Promise<AuthorizedArtifact | null> {
  const object = await env.HOSTED_SITES_BUCKET.get(
    sharedThreadArtifactPolicyKey(record.publicBrand, record.threadId),
  );
  if (!object) return null;
  const parsed = sharedThreadArtifactPolicySchema.safeParse(
    await new Response(object.body).json(),
  );
  if (
    !parsed.success ||
    parsed.data.threadId !== record.threadId ||
    parsed.data.publicBrand !== record.publicBrand ||
    parsed.data.status !== "active" ||
    sharedThreadPolicyAudience(parsed.data) !== "public"
  )
    return null;
  const target = parsed.data.resources[record.publicToken];
  return target?.kind === record.targetKind &&
    (record.targetId === undefined || target.id === record.targetId)
    ? {
        layout: layoutOfSegment(record.publicBrand),
        target,
        ogTarget: {
          kind: "thread",
          id: record.threadId,
          targetId: target.id,
          token: record.publicToken,
          publicBrand: record.publicBrand,
        },
      }
    : null;
}

/** Authorization is evaluated before reading these immutable cached bytes. */
async function serveAuthorizedArtifact(
  request: Request,
  env: Env,
  pathname: string,
  artifact: AuthorizedArtifact,
  execution: ExecutionContext,
): Promise<Response> {
  if (artifact.target.kind === "html") {
    return withHostedSiteAccess(request, env, artifact.target.siteId, () => {
      return serveAuthorizedArtifactContent(
        request,
        env,
        pathname,
        artifact,
        execution,
      );
    });
  }
  return serveAuthorizedArtifactContent(
    request,
    env,
    pathname,
    artifact,
    execution,
  );
}

async function serveAuthorizedArtifactContent(
  request: Request,
  env: Env,
  pathname: string,
  artifact: AuthorizedArtifact,
  execution: ExecutionContext,
): Promise<Response> {
  const denied = () => {
    return privateResponse(notFoundResponse());
  };
  const { target } = artifact;
  const segment = LAYOUT_SEGMENT[artifact.layout];
  // Image Resizing caches derivatives outside this Worker's policy checks.
  // Public files must re-enter authorization even when their bytes are warm.
  if (
    target.kind === "file" &&
    (pathname !== "/" || request.headers.get("Via")?.includes("image-resizing"))
  )
    return denied();
  if (
    target.kind === "file" &&
    new URL(request.url).searchParams.has("thumbnail")
  ) {
    const bucket = env.PRIVATE_ARTIFACTS_BUCKET;
    if (!bucket) return denied();
    return artifactFileResponse(
      await serveArtifactThumbnail(request, {
        sourceKey: `private:${target.key}`,
        images: env.IMAGES,
        readSource: () => {
          return serveArtifactFile(new Request(request.url), bucket, target);
        },
        waitUntil: (promise) => {
          return execution.waitUntil(promise);
        },
      }),
    );
  }
  const cacheUrl = new URL(request.url);
  cacheUrl.pathname = `/__artifact-content/${segment}/${target.kind === "html" ? `${target.snapshotId}/${target.id}` : encodeURIComponent(target.key)}${pathname}`;
  cacheUrl.search = `?html=${acceptsHtml(request)}`;
  const key = new Request(cacheUrl);
  // Cache bytes separately from authorization. Delivery applies its browser
  // cache policy after this lookup; every network request checks the grant.
  const cache = (caches as CacheStorage & { readonly default: Cache }).default;
  const rangedFile = target.kind === "file" && request.headers.has("Range");
  const cached = rangedFile ? undefined : await cache.match(key);
  if (cached) {
    const response = new Response(
      request.method === "HEAD" ? null : cached.body,
      { status: cached.status, headers: [...cached.headers] },
    );
    if (target.kind === "file") return artifactFileResponse(response);
    return withArtifactOg(
      request,
      privateResponse(response),
      env.ARTIFACT_OG_API_ORIGIN,
      artifact.ogTarget,
    );
  }
  let response: Response;
  if (target.kind === "html") {
    response = await serveManifestFile(
      request,
      env,
      pathname,
      {
        prefix: `shared-artifacts/${segment}/${target.snapshotId}/${target.id}`,
        spaFallback: target.manifest.spaFallback,
      },
      target.manifest,
    );
  } else {
    if (!env.PRIVATE_ARTIFACTS_BUCKET) return denied();
    response = await serveArtifactFile(
      request,
      env.PRIVATE_ARTIFACTS_BUCKET,
      target,
    );
  }
  if (request.method === "GET" && response.status === 200 && !rangedFile) {
    const stored = response.clone();
    stored.headers.set("Cache-Control", "public, max-age=86400");
    execution.waitUntil(cache.put(key, stored));
  }
  // File artifacts keep their original bytes; only hosted sites receive OG.
  if (target.kind === "file") return artifactFileResponse(response);
  return withArtifactOg(
    request,
    privateResponse(response),
    env.ARTIFACT_OG_API_ORIGIN,
    artifact.ogTarget,
  );
}

export default {
  fetch(
    request: Request,
    env: Env,
    execution: ExecutionContext,
  ): Promise<Response> {
    if (env.OKOU_PREVIEW_JOB_REF) {
      // Reject foreign hosts before any callback, download or custom-domain lookup.
      const hostname = new URL(request.url).hostname;
      if (
        !siteSlugFromHost(
          hostname,
          env.OKOU_HOST_DOMAIN,
          env.OKOU_PREVIEW_JOB_REF,
        )
      ) {
        return Promise.resolve(privateResponse(notFoundResponse()));
      }
      const { prefix } = hostedPreviewScope(env.OKOU_PREVIEW_JOB_REF);
      const bucket = env.HOSTED_SITES_BUCKET;
      env = {
        ...env,
        HOSTED_SITES_BUCKET: {
          get: (key, options) => {
            return bucket.get(prefix + key, options);
          },
          head: (key) => {
            return bucket.head(prefix + key);
          },
        },
      };
    }
    if (request.method === "OPTIONS") {
      return Promise.resolve(optionsResponse(request));
    }
    // The reserved callback never reaches publisher-controlled HTML, including
    // missing/renamed Sites, storage outages and preparation-only configurations.
    // The banner's favorite action is reserved the same way.
    return hostedSiteAuthCallback(request, env)
      .then(async (callback) => {
        return (
          callback ??
          (await hostedSiteFavorite(request, env)) ??
          serveHostedSite(request, env, execution)
        );
      })
      .catch(() => {
        // A registry/policy/storage failure is unavailable, never anonymous access.
        return new Response("Artifact unavailable", {
          status: 503,
          headers: {
            "Cache-Control": PRIVATE_NO_STORE_CACHE_CONTROL,
            "Referrer-Policy": "no-referrer",
          },
        });
      })
      .then((response) => {
        return corsResponse(
          hostedSiteRecoveryResponse(request, env, response),
          request,
        );
      });
  },
};
