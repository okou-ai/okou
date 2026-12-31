import {
  array,
  boolean,
  coerce,
  iso,
  number,
  object,
  string,
  uuid,
  type infer as Infer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { artifactSummarySchema } from "./artifact-catalog";
import { apiErrorSchema } from "./errors";

export const artifactDirectoryRowSchema = object({
  threadId: uuid().nullable(),
  artifact: artifactSummarySchema,
});
export type ArtifactDirectoryRow = Infer<typeof artifactDirectoryRowSchema>;

// Only the signed-in member's relation. No authority or file metadata.
export const userArtifactSchema = object({
  artifactId: uuid(),
  createdAt: iso.datetime({ precision: 6 }),
});
export type UserArtifact = Infer<typeof userArtifactSchema>;

const userArtifactPageSchema = object({
  reset: boolean(),
  throughSeq: number().int().nonnegative(),
  more: boolean(),
  upserts: array(userArtifactSchema),
  deletes: array(uuid()),
});
export type UserArtifactPage = Infer<typeof userArtifactPageSchema>;

// Disjoint sets: only the last event per id in this contiguous page survives.
// A reset atomically replaces the entire local catalog, even when empty.
export const artifactSyncPageSchema = object({
  userId: string(),
  orgId: string(),
  reset: boolean(),
  throughSeq: number().int().nonnegative(),
  more: boolean(),
  upserts: array(artifactDirectoryRowSchema),
  deletes: array(uuid()),
  favorites: userArtifactPageSchema.optional(),
});
export type ArtifactSyncPage = Infer<typeof artifactSyncPageSchema>;

export const artifactSyncContract = initContract().router({
  read: {
    method: "GET",
    path: "/api/artifacts/sync",
    headers: authHeadersSchema,
    query: object({
      since: coerce.number().int().nonnegative().optional(),
      // Omit for directory-only readers. -1 requests the initial relation snapshot.
      favoritesSince: coerce.number().int().min(-1).optional(),
    }),
    responses: {
      200: artifactSyncPageSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "Read a personal artifact directory snapshot or a contiguous page of changes",
  },
});
