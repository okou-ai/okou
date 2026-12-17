import {
  discriminatedUnion,
  literal,
  number,
  object,
  record,
  string,
  url,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  runnerGroupSchema,
  runnerHeartbeatGenerationSchema,
} from "./runner-primitives";

const framework = zEnum(["claude-code", "codex", "pi", "antigravity"]);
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

// The file identity covers the native Session selection, including sidecars.
// It is opaque to storage. Only the exporter and importer interpret the files.
const archive = object({
  kind: zEnum(["full", "session"]),
  layoutVersion: literal(1),
  framework,
  sessionIdentitySha256: sha256,
  compressedBytes: number().int().positive(),
  compressedSha256: sha256,
  uncompressedBytes: number().int().positive(),
  uncompressedSha256: sha256,
}).strict();

export const homeBackupScopeSchema = object({
  ...owner,
  ...generation,
  ...processIdentity,
  runnerGroup: runnerGroupSchema,
}).strict();

export const homeBackupManifestSchema = object({
  version: literal(1),
  scope: homeBackupScopeSchema,
  attemptId: uuid(),
  archive,
  etag: string().min(1).max(128),
}).strict();

const request = { ...generation, ...processIdentity };
const body = discriminatedUnion("action", [
  object({ action: literal("prepare"), ...request, archive }).strict(),
  object({
    action: literal("commit"),
    ...request,
    archive,
    attemptId: uuid(),
  }).strict(),
  object({
    action: literal("read"),
    ...request,
    ...owner,
    runId: uuid(),
    framework,
  }).strict(),
]);

export type HomeBackupRequest = zInfer<typeof body>;
export type HomeBackupScope = zInfer<typeof homeBackupScopeSchema>;
export type HomeBackupManifest = zInfer<typeof homeBackupManifestSchema>;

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
          attemptId: uuid(),
          url: url(),
          headers: record(string(), string()),
        }),
        object({ action: literal("commit"), attemptId: uuid() }),
        object({
          action: literal("read"),
          manifest: homeBackupManifestSchema,
          url: url(),
        }),
      ]),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Authorize one private backup of the expected Thread Home generation",
  },
});
