import {
  array,
  boolean,
  coerce,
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
});
export type ArtifactSyncPage = Infer<typeof artifactSyncPageSchema>;

export const artifactSyncContract = initContract().router({
  read: {
    method: "GET",
    path: "/api/artifacts/sync",
    headers: authHeadersSchema,
    query: object({ since: coerce.number().int().nonnegative().optional() }),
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
