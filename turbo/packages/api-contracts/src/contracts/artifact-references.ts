import {
  boolean,
  type infer as zInfer,
  literal,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  url as zUrl,
} from "zod";
import {
  messageArtifactDetailSchema,
  messageArtifactDriveStatusSchema,
} from "./message-artifact";
import { artifactUrlSchema } from "../validators/artifact-references";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

export {
  artifactReferencePath,
  artifactReferenceSchema,
  artifactUrlSchema,
  parseArtifactReference,
} from "../validators/artifact-references";

export function artifactShareReferencePath(
  reference: string,
  filename: string,
): string {
  const hash = string()
    .regex(/^[a-z0-9]{10}$/u)
    .parse(reference);
  const extension =
    filename.toLowerCase().match(/\.[a-z0-9]{1,12}$/u)?.[0] ?? "";
  return `/artifacts/${hash}${extension}`;
}

const downloadFallbackFromSchema = zEnum([
  "anonymous",
  "401",
  "403",
  "404",
  "download_restricted",
]);
export type DownloadFallbackFrom = zInfer<typeof downloadFallbackFromSchema>;

const c = initContract();
export const artifactReferencesContract = c.router({
  byUrl: {
    method: "GET",
    path: "/api/artifacts/by-url",
    headers: authHeadersSchema,
    query: object({ url: string().min(1).max(8192) }),
    responses: {
      200: messageArtifactDetailSchema,
      500: apiErrorSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Read one message artifact by its stable link",
  },
  driveStatus: {
    method: "GET",
    path: "/api/artifacts/files/:publicationId/drive-status",
    headers: authHeadersSchema,
    pathParams: object({ publicationId: uuid() }),
    query: object({ chatThreadId: uuid() }),
    responses: {
      200: messageArtifactDriveStatusSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Read one publication's Drive status in the viewing chat",
  },
  ownerArtifact: {
    method: "GET",
    path: "/api/artifact-references/:reference/owner-artifact",
    headers: authHeadersSchema,
    pathParams: object({
      reference: string().regex(
        /^(?:[a-f0-9]{32}|[a-z0-9]{10})(?:\.[a-z0-9]{1,12})?$/u,
      ),
    }),
    responses: {
      200: object({ artifactId: uuid() }),
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Resolve an artifact reference to its owner's catalog entry",
  },
  read: {
    method: "GET",
    path: "/api/artifact-references/:reference/read",
    headers: authHeadersSchema,
    pathParams: object({
      reference: string().regex(
        /^(?:[a-f0-9]{32}|[a-z0-9]{10})(?:\.[a-z0-9]{1,12})?$/u,
      ),
    }),
    responses: {
      200: object({
        url: zUrl(),
        filename: string(),
        contentType: string(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Authorize artifact content using owner, organization, or public access",
  },
  publicUrl: {
    method: "GET",
    path: "/api/artifact-references/:reference/public",
    pathParams: object({
      reference: string().regex(
        /^(?:[a-f0-9]{32}|[a-z0-9]{10})(?:\.[a-z0-9]{1,12})?$/u,
      ),
    }),
    query: object({
      // Diagnostic context only. Public access never depends on this value.
      downloadFallbackFrom: downloadFallbackFromSchema.optional(),
    }),
    responses: {
      200: object({
        url: zUrl(),
        expiresAt: string().optional(),
        downloadUrl: zUrl(),
        sharedThreadSnapshot: literal(true).optional(),
        editorArtifactId: uuid().optional(),
        preview: object({
          title: string().optional(),
          filename: string(),
          contentType: string(),
          previewImageUrl: zUrl().optional(),
        }),
      }),
      400: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Resolve a public artifact or active conversation snapshot to its content URL and preview metadata",
  },
  resolve: {
    method: "GET",
    path: "/api/artifact-references/:reference",
    headers: authHeadersSchema,
    // Management selectors are owner-only. The editable-file selector requires the current editor grant.
    query: object({
      kind: zEnum(["file", "html", "artifact", "editable-file"]).optional(),
    }),
    pathParams: object({
      reference: string().regex(
        /^(?:[a-f0-9]{32}|[a-z0-9]{10})(?:\.[a-z0-9]{1,12})?$/u,
      ),
    }),
    responses: {
      200: object({
        url: zUrl(),
        expiresAt: string(),
        downloadUrl: zUrl(),
        // A denied App action retains a guarded URL for installed native readers.
        downloadAllowed: boolean().optional(),
        sharedThreadSnapshot: literal(true).optional(),
        editorArtifactId: uuid().optional(),
        filename: string(),
        contentType: string(),
        sizeBytes: number().int().nonnegative().optional(),
        previewImageUrl: artifactUrlSchema.optional(),
        artifactId: uuid().optional(),
        title: string().optional(),
        target: object({ kind: zEnum(["file", "html"]), id: uuid() }),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Authorize an owner, organization, or active conversation snapshot reference and resolve temporary content",
  },
});
