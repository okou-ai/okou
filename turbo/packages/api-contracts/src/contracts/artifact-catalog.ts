import {
  array,
  boolean,
  coerce,
  discriminatedUnion,
  iso,
  literal,
  number,
  object,
  string,
  url,
  uuid,
  enum as zEnum,
  type ZodType,
} from "zod";

import { artifactIdPathParamsSchema } from "../validators/artifact-catalog";
import { authHeadersSchema, initContract } from "./base";
import {
  chatThreadArtifactGoogleDriveSyncSchema,
  type ChatThreadArtifactGoogleDriveSync,
} from "./artifact-google-drive-sync";
import { apiErrorSchema, type ApiErrorResponse } from "./errors";
import type {
  AnyRouteTypeSlots,
  AppRoute,
  AppRouteSpec,
  NoBodyMarker,
  ZodSchema,
} from "./trpc-contract";

const c = initContract();

export const ARTIFACT_CATALOG_KINDS = [
  "file",
  "hosted-site",
  "image",
  "avatar",
  "presentation",
  "shared-thread",
] as const;

export type ArtifactCatalogKind = (typeof ARTIFACT_CATALOG_KINDS)[number];
/**
 * Retains `"video"` solely on `GET /api/artifacts/catalog` request query input
 * while the pinned iOS 0.73.0 App Review snapshot (#51517) enforces request
 * enum compatibility. All response kinds and stored artifacts are normalized
 * to `"file"` (with `category: "video"`).
 */
export type ArtifactCatalogListQueryKind = ArtifactCatalogKind | "video";

export const ARTIFACT_CATALOG_CATEGORIES = [
  "document",
  "presentation",
  "website",
  "spreadsheet",
  "image",
  "video",
  "audio",
  "other",
] as const;

export type ArtifactCatalogCategory =
  (typeof ARTIFACT_CATALOG_CATEGORIES)[number];

interface ArtifactThumbnail {
  url: string;
}

export interface ArtifactChatReference {
  readonly projectId: string | null;
}

interface ArtifactSummaryBase {
  id: string;
  kind: ArtifactCatalogKind;
  title: string;
  thumbnail: ArtifactThumbnail | null;
  accessRole?: "editor";
  /** Lightweight projection URL for resource-link deduplication. */
  sourceUrl?: string;
  aliasUrl?: string;
  /** Shared-conversation identity for direct navigation from the catalog. */
  sharedThreadId?: string;
  /** Unified artifact visibility (`private | organization | public`). */
  visibility?: "private" | "organization" | "public";
  /** An eligible new chat destination, resolved for the current Library viewer. */
  chatReference?: ArtifactChatReference;
  createdAt: string;
  updatedAt: string;
}

export type ArtifactSummary = ArtifactSummaryBase & {
  /** Display category supplied by the gated Library list. */
  category?: ArtifactCatalogCategory;
  /** Current, authorized original conversation for the Library list. */
  sourceChatThread?: { id: string; title: string };
} & (
    | { kind: "shared-thread"; sharedThreadId: string }
    | { kind: Exclude<ArtifactCatalogKind, "shared-thread"> }
  );

interface ArtifactFile {
  id: string;
  filename: string;
  contentType: string;
  size: number;
  url: string;
  previewImageUrl: string | null;
}

interface ArtifactHostedSite {
  id: string;
  slug: string;
  publicSlug: string;
  url: string;
  deploymentVersion: number | null;
  entrypoint: string;
  spaFallback: boolean;
}

interface ArtifactDetailCommon extends ArtifactSummaryBase {
  sourceChatThreadId?: string;
  googleDriveConnectionId?: string;
  googleDriveSync?: ChatThreadArtifactGoogleDriveSync;
}

interface FileArtifactDetail extends ArtifactDetailCommon {
  kind: "file";
  file: ArtifactFile;
}

interface ImageArtifactDetail extends ArtifactDetailCommon {
  kind: "image";
  file: ArtifactFile;
  model: string | null;
  provider: string | null;
}

interface AvatarArtifactDetail extends ArtifactDetailCommon {
  kind: "avatar";
  file: ArtifactFile;
  model: string | null;
  durationSeconds: number | null;
}

interface HostedSiteArtifactDetail extends ArtifactDetailCommon {
  kind: "hosted-site";
  site: ArtifactHostedSite;
}

interface PresentationArtifactDetail extends ArtifactDetailCommon {
  kind: "presentation";
  site: ArtifactHostedSite;
}

interface SharedThreadArtifactDetail extends ArtifactDetailCommon {
  kind: "shared-thread";
  sharedThreadId: string;
  sharedThread: { id: string };
}

export type ArtifactDetail =
  | FileArtifactDetail
  | ImageArtifactDetail
  | AvatarArtifactDetail
  | HostedSiteArtifactDetail
  | PresentationArtifactDetail
  | SharedThreadArtifactDetail;

export interface ArtifactCatalogAuthHeaders {
  readonly authorization?: string;
}

export type ArtifactCatalogDirection = "asc" | "desc";

export interface ArtifactCatalogListQuery {
  readonly limit?: number;
  readonly cursor?: string;
  readonly kind?: ArtifactCatalogListQueryKind;
  readonly category?: ArtifactCatalogCategory;
  readonly projectId?: string;
  readonly chatThreadId?: string;
  readonly keyword?: string;
  readonly direction?: ArtifactCatalogDirection;
}

export interface ArtifactCatalogListClientQuery {
  readonly limit?: unknown;
  readonly cursor?: string;
  readonly kind?: ArtifactCatalogListQueryKind;
  readonly category?: ArtifactCatalogCategory;
  readonly projectId?: string;
  readonly chatThreadId?: string;
  readonly keyword?: string;
  readonly direction?: ArtifactCatalogDirection;
}

export interface ArtifactCatalogGetQuery {
  /** Resolve an owned shared conversation to its catalog identity. */
  readonly sourceKind?: "shared-thread";
  /** Current-view thread account context; does not change artifact ownership. */
  readonly chatThreadId?: string;
  /** Recheck whether the artifact can be added to a new chat. */
  readonly forChat?: "1";
}

export interface ArtifactCatalogGetClientQuery {
  readonly sourceKind?: "shared-thread";
  /** Current-view thread account context; does not change artifact ownership. */
  readonly chatThreadId?: string;
  readonly forChat?: "1";
}

export interface ArtifactIdPathParams {
  readonly artifactId: string;
}

export interface ArtifactCatalogListResponse {
  artifacts: ArtifactSummary[];
  nextCursor: string | null;
  projectId?: string;
}

export interface ArtifactCatalogRequestOptions {
  readonly extraHeaders?: Record<string, string>;
  readonly fetchOptions?: RequestInit;
}

export interface ArtifactCatalogListServerRequest extends ArtifactCatalogRequestOptions {
  readonly headers: ArtifactCatalogAuthHeaders;
  readonly query: ArtifactCatalogListQuery;
}

export interface ArtifactCatalogListClientRequest extends ArtifactCatalogRequestOptions {
  readonly headers?: ArtifactCatalogAuthHeaders;
  readonly query?: ArtifactCatalogListClientQuery;
}

export interface ArtifactCatalogGetServerRequest extends ArtifactCatalogRequestOptions {
  readonly headers: ArtifactCatalogAuthHeaders;
  readonly params: ArtifactIdPathParams;
  readonly query: ArtifactCatalogGetQuery;
}

export interface ArtifactCatalogGetClientRequest extends ArtifactCatalogRequestOptions {
  readonly headers?: ArtifactCatalogAuthHeaders;
  readonly params: ArtifactIdPathParams;
  readonly query?: ArtifactCatalogGetClientQuery;
}

export interface ArtifactCatalogPreviewResponse {
  readonly url: string;
  readonly expiresAt: string | null;
  readonly previewImageUrl?: string;
}

export interface ArtifactCatalogPreviewServerRequest extends ArtifactCatalogRequestOptions {
  readonly headers: ArtifactCatalogAuthHeaders;
  readonly params: ArtifactIdPathParams;
}

export interface ArtifactCatalogPreviewClientRequest extends ArtifactCatalogRequestOptions {
  readonly headers?: ArtifactCatalogAuthHeaders;
  readonly params: ArtifactIdPathParams;
}

export interface ArtifactCatalogDeleteServerRequest extends ArtifactCatalogRequestOptions {
  readonly headers: ArtifactCatalogAuthHeaders;
  readonly params: ArtifactIdPathParams;
}

export interface ArtifactCatalogDeleteClientRequest extends ArtifactCatalogRequestOptions {
  readonly headers?: ArtifactCatalogAuthHeaders;
  readonly params: ArtifactIdPathParams;
}

export type ArtifactCatalogApiErrorRouteResponse<TStatus extends number> = {
  readonly status: TStatus;
  readonly body: ApiErrorResponse;
};

export type ArtifactCatalogListRouteResponse =
  | { readonly status: 200; readonly body: ArtifactCatalogListResponse }
  | ArtifactCatalogApiErrorRouteResponse<401>
  | ArtifactCatalogApiErrorRouteResponse<403>;

export type ArtifactCatalogGetRouteResponse =
  | { readonly status: 200; readonly body: ArtifactDetail }
  | ArtifactCatalogApiErrorRouteResponse<401>
  | ArtifactCatalogApiErrorRouteResponse<403>
  | ArtifactCatalogApiErrorRouteResponse<404>;

export type ArtifactCatalogPreviewRouteResponse =
  | { readonly status: 200; readonly body: ArtifactCatalogPreviewResponse }
  | ArtifactCatalogApiErrorRouteResponse<401>
  | ArtifactCatalogApiErrorRouteResponse<403>
  | ArtifactCatalogApiErrorRouteResponse<404>;

export type ArtifactCatalogDeleteRouteResponse =
  | { readonly status: 200; readonly body: { readonly deleted: true } }
  | ArtifactCatalogApiErrorRouteResponse<400>
  | ArtifactCatalogApiErrorRouteResponse<401>
  | ArtifactCatalogApiErrorRouteResponse<403>
  | ArtifactCatalogApiErrorRouteResponse<404>
  | ArtifactCatalogApiErrorRouteResponse<500>
  | ArtifactCatalogApiErrorRouteResponse<503>;

export interface ArtifactCatalogListRouteTypes extends AnyRouteTypeSlots {
  readonly serverRequest: ArtifactCatalogListServerRequest;
  readonly clientRequest: ArtifactCatalogListClientRequest | undefined;
  readonly response: ArtifactCatalogListRouteResponse;
}

export interface ArtifactCatalogGetRouteTypes extends AnyRouteTypeSlots {
  readonly serverRequest: ArtifactCatalogGetServerRequest;
  readonly clientRequest: ArtifactCatalogGetClientRequest;
  readonly response: ArtifactCatalogGetRouteResponse;
}

export interface ArtifactCatalogPreviewRouteTypes extends AnyRouteTypeSlots {
  readonly serverRequest: ArtifactCatalogPreviewServerRequest;
  readonly clientRequest: ArtifactCatalogPreviewClientRequest;
  readonly response: ArtifactCatalogPreviewRouteResponse;
}

export interface ArtifactCatalogDeleteRouteTypes extends AnyRouteTypeSlots {
  readonly serverRequest: ArtifactCatalogDeleteServerRequest;
  readonly clientRequest: ArtifactCatalogDeleteClientRequest;
  readonly response: ArtifactCatalogDeleteRouteResponse;
}

const artifactKindSchema = zEnum(ARTIFACT_CATALOG_KINDS);
const artifactListQueryKindSchema = zEnum([...ARTIFACT_CATALOG_KINDS, "video"]);
const artifactCategorySchema = zEnum(ARTIFACT_CATALOG_CATEGORIES);

/**
 * Static preview descriptor rendered by the catalog grid. Absent when the
 * artifact has no pre-rendered image yet.
 */
const artifactThumbnailSchema = object({
  url: string(),
});

/**
 * The catalog list returns only the metadata every kind shares. Kind-specific
 * attributes are loaded from the detail endpoint after a card is opened. Shared
 * conversations include their destination identity so native links need no
 * detail request.
 */
const artifactSummaryBaseSchema = object({
  accessRole: zEnum(["editor"]).optional(),
  id: uuid(),
  kind: artifactKindSchema,
  title: string(),
  thumbnail: artifactThumbnailSchema.nullable(),
  sourceUrl: string().optional(),
  aliasUrl: string().optional(),
  sharedThreadId: uuid().optional(),
  visibility: zEnum(["private", "organization", "public"]).optional(),
  chatReference: object({ projectId: uuid().nullable() }).optional(),
  createdAt: string(),
  updatedAt: string(),
});

const artifactLibrarySummarySchema = artifactSummaryBaseSchema.extend({
  category: artifactCategorySchema.optional(),
  sourceChatThread: object({ id: uuid(), title: string() }).optional(),
});

export const artifactSummarySchema = discriminatedUnion("kind", [
  artifactLibrarySummarySchema.extend({
    kind: literal("shared-thread"),
    sharedThreadId: uuid(),
  }),
  artifactLibrarySummarySchema.extend({
    kind: artifactKindSchema.exclude(["shared-thread"]),
  }),
]);

const artifactCatalogListQuerySchema = object({
  limit: coerce.number().int().positive().max(200).optional(),
  cursor: string().optional(),
  kind: artifactListQueryKindSchema.optional(),
  category: artifactCategorySchema.optional(),
  // Legacy clients only. Project-scoped requests return an empty page.
  projectId: uuid().optional(),
  chatThreadId: uuid().optional(),
  keyword: string().trim().min(1).max(256).optional(),
  direction: zEnum(["asc", "desc"]).optional(),
});

const artifactCatalogGetQuerySchema = object({
  sourceKind: literal("shared-thread").optional(),
  chatThreadId: uuid().optional(),
  forChat: literal("1").optional(),
});

const artifactCatalogListResponseSchema = object({
  artifacts: array(artifactSummarySchema),
  nextCursor: string().nullable(),
  projectId: uuid().optional(),
});

/**
 * The stored file backing a `file`, `image`, `video`, or `avatar` artifact.
 */
const artifactFileSchema = object({
  id: uuid(),
  filename: string(),
  contentType: string(),
  size: number(),
  url: string(),
  previewImageUrl: string().nullable(),
});

/**
 * The hosted deployment backing a `hosted-site` or `presentation` artifact.
 * Version state stays owned by the hosted deployment records.
 */
const artifactHostedSiteSchema = object({
  id: uuid(),
  slug: string(),
  publicSlug: string(),
  url: string(),
  deploymentVersion: number().nullable(),
  entrypoint: string(),
  spaFallback: boolean(),
});

// Drive metadata is loaded lazily for detail requests with thread context only.
const artifactDetailBaseSchema = artifactSummaryBaseSchema.extend({
  sourceChatThreadId: uuid().optional(),
  googleDriveConnectionId: uuid().optional(),
  googleDriveSync: chatThreadArtifactGoogleDriveSyncSchema.optional(),
});

export const artifactDetailSchema = discriminatedUnion("kind", [
  artifactDetailBaseSchema.extend({
    kind: literal("file"),
    file: artifactFileSchema,
  }),
  artifactDetailBaseSchema.extend({
    kind: literal("image"),
    file: artifactFileSchema,
    model: string().nullable(),
    provider: string().nullable(),
  }),
  artifactDetailBaseSchema.extend({
    kind: literal("avatar"),
    file: artifactFileSchema,
    model: string().nullable(),
    durationSeconds: number().nullable(),
  }),
  artifactDetailBaseSchema.extend({
    kind: literal("hosted-site"),
    site: artifactHostedSiteSchema,
  }),
  artifactDetailBaseSchema.extend({
    kind: literal("presentation"),
    site: artifactHostedSiteSchema,
  }),
  artifactDetailBaseSchema.extend({
    kind: literal("shared-thread"),
    sharedThreadId: uuid(),
    sharedThread: object({ id: uuid() }),
  }),
]);

const artifactCatalogPreviewResponseSchema = object({
  url: url(),
  expiresAt: iso.datetime().nullable(),
  previewImageUrl: url().optional(),
});

const artifactCatalogRuntimeSpec = {
  list: {
    method: "GET",
    path: "/api/artifacts/catalog",
    headers: authHeadersSchema,
    query: artifactCatalogListQuerySchema,
    responses: {
      200: artifactCatalogListResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "List the caller's artifacts from the artifact catalog",
  },
  get: {
    method: "GET",
    path: "/api/artifacts/catalog/:artifactId",
    headers: authHeadersSchema,
    pathParams: artifactIdPathParamsSchema,
    query: artifactCatalogGetQuerySchema,
    responses: {
      200: artifactDetailSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Get one artifact with its kind-specific detail",
  },
  preview: {
    method: "GET",
    path: "/api/artifacts/catalog/:artifactId/preview",
    headers: authHeadersSchema,
    pathParams: artifactIdPathParamsSchema,
    responses: {
      200: artifactCatalogPreviewResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Resolve a hosted-site or presentation artifact's preview URL and cover by artifact ID",
  },
  delete: {
    method: "DELETE",
    path: "/api/artifacts/catalog/:artifactId",
    headers: authHeadersSchema,
    pathParams: artifactIdPathParamsSchema,
    body: c.noBody(),
    responses: {
      200: object({ deleted: literal(true) }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Delete an owned artifact and withdraw its Okou links",
  },
} as const satisfies Record<
  "list" | "get" | "preview" | "delete",
  AppRouteSpec
>;

type ArtifactCatalogResponses<T> = Readonly<Record<number, ZodType>> & {
  readonly 200: ZodType<T>;
};

export type ArtifactCatalogListRoute =
  AppRoute<ArtifactCatalogListRouteTypes> & {
    readonly method: "GET";
    readonly path: "/api/artifacts/catalog";
    readonly body?: never;
    readonly pathParams?: never;
    readonly headers: ZodSchema<
      ArtifactCatalogAuthHeaders,
      ArtifactCatalogAuthHeaders
    >;
    readonly query: ZodType<
      ArtifactCatalogListQuery,
      ArtifactCatalogListClientQuery
    >;
    readonly responses: ArtifactCatalogResponses<ArtifactCatalogListResponse>;
  };

export type ArtifactCatalogGetRoute = AppRoute<ArtifactCatalogGetRouteTypes> & {
  readonly method: "GET";
  readonly path: "/api/artifacts/catalog/:artifactId";
  readonly body?: never;
  readonly headers: ZodSchema<
    ArtifactCatalogAuthHeaders,
    ArtifactCatalogAuthHeaders
  >;
  readonly pathParams: ZodType<ArtifactIdPathParams, ArtifactIdPathParams>;
  readonly query: ZodType<
    ArtifactCatalogGetQuery,
    ArtifactCatalogGetClientQuery
  >;
  readonly responses: ArtifactCatalogResponses<ArtifactDetail>;
};

export type ArtifactCatalogPreviewRoute =
  AppRoute<ArtifactCatalogPreviewRouteTypes> & {
    readonly method: "GET";
    readonly path: "/api/artifacts/catalog/:artifactId/preview";
    readonly body?: never;
    readonly query?: never;
    readonly headers: ZodSchema<
      ArtifactCatalogAuthHeaders,
      ArtifactCatalogAuthHeaders
    >;
    readonly pathParams: ZodType<ArtifactIdPathParams, ArtifactIdPathParams>;
    readonly responses: ArtifactCatalogResponses<ArtifactCatalogPreviewResponse>;
  };

export type ArtifactCatalogContract = {
  readonly list: ArtifactCatalogListRoute;
  readonly get: ArtifactCatalogGetRoute;
  readonly preview: ArtifactCatalogPreviewRoute;
  readonly delete: AppRoute<ArtifactCatalogDeleteRouteTypes> & {
    readonly method: "DELETE";
    readonly path: "/api/artifacts/catalog/:artifactId";
    readonly headers: ZodSchema<
      ArtifactCatalogAuthHeaders,
      ArtifactCatalogAuthHeaders
    >;
    readonly pathParams: ZodType<ArtifactIdPathParams, ArtifactIdPathParams>;
    readonly body: NoBodyMarker;
    readonly query?: never;
    readonly responses: ArtifactCatalogResponses<{ readonly deleted: true }>;
  };
};

// Keep runtime validation from the Zod-backed router while exposing compact,
// explicit request and response slots to downstream API and app typechecks.
export const artifactCatalogContract: ArtifactCatalogContract = c.router(
  artifactCatalogRuntimeSpec,
);
export {
  artifactIdPathParamsSchema,
  chatArtifactCatalogChangedEvent,
} from "../validators/artifact-catalog";
