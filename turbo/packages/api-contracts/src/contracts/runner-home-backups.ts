import {
  array,
  discriminatedUnion,
  enum as zEnum,
  literal,
  number,
  object,
  record,
  string,
  url,
  uuid,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  runnerGroupSchema,
  runnerHeartbeatGenerationSchema,
} from "./runner-primitives";

const sha256 = string().regex(/^[a-f0-9]{64}$/);
const ownerId = string().regex(/^[A-Za-z0-9_-]{1,128}$/);
const owner = { orgId: ownerId, userId: ownerId };
const generation = {
  threadId: uuid(),
  sourceRunId: uuid(),
  reuseKey: string().max(128),
  profile: string().min(1).max(64),
};
const processIdentity = {
  runnerId: uuid(),
  heartbeatGeneration: runnerHeartbeatGenerationSchema,
};

// A Thread can keep its Home across CLI switches. Session continuation is
// decided separately from access to the archived files.
export const homeBackupScopeSchema = object({
  ...owner,
  ...generation,
  ...processIdentity,
  runnerGroup: runnerGroupSchema,
}).strict();

// A Session-only fallback cannot attest that a full Home was preserved.
export const homeBackupKindSchema = zEnum(["full", "session"]);

// Return the quoted ETag header from each R2 UploadPart in part-number order.
const partEtag = string().regex(/^"[a-f0-9]{32}"$/);
// R2's per-request limit also applies to UploadPart.
// https://developers.cloudflare.com/r2/platform/limits/
const maxPartBytes = 5 * 1024 ** 3 - 5 * 1024 ** 2;
const part = object({
  bytes: number().int().positive().max(maxPartBytes),
  sha256,
}).strict();
const grant = object({
  url: url(),
  headers: record(string(), string()),
});
const request = { ...generation, ...processIdentity };
const body = discriminatedUnion("action", [
  object({
    action: literal("prepare"),
    ...request,
    kind: homeBackupKindSchema,
    parts: array(part).min(1).max(1000),
  }).strict(),
  object({
    action: literal("commit"),
    ...request,
    uploadToken: string().min(1).max(8192),
    partEtags: array(partEtag).min(1).max(1000),
  }).strict(),
  object({
    action: literal("read"),
    ...request,
    ...owner,
    runId: uuid(),
  }).strict(),
]);

export type HomeBackupRequest = zInfer<typeof body>;
export type HomeBackupScope = zInfer<typeof homeBackupScopeSchema>;

export const runnerHomeBackupsContract = initContract().router({
  access: {
    method: "POST",
    path: "/api/runners/home-backups",
    headers: authHeadersSchema,
    body,
    responses: {
      200: discriminatedUnion("action", [
        object({
          action: literal("prepare"),
          uploadToken: string(),
          parts: array(grant),
        }),
        // Prepare can also confirm an existing backup without staging parts.
        object({ action: literal("commit") }),
        object({
          action: literal("read"),
          metadata: object({ sourceRunId: generation.sourceRunId }).strict(),
          ...grant.shape,
        }),
      ]),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Publish or read the single private Home backup for a Thread",
  },
});
