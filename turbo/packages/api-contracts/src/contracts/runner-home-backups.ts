import {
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
import { runnerHeartbeatGenerationSchema } from "./runner-primitives";

const sha256 = string().regex(/^[a-f0-9]{64}$/);
const sourceRunId = uuid();
const runner = {
  profile: string().min(1).max(64),
  runnerId: uuid(),
  heartbeatGeneration: runnerHeartbeatGenerationSchema,
};

// A Session-only fallback cannot attest that a full Home was preserved.
export const homeBackupKindSchema = zEnum(["full", "session"]);

// R2's per-request limit for a single PutObject upload (5 GiB - 5 MiB).
// https://developers.cloudflare.com/r2/platform/limits/
const maxObjectBytes = 5 * 1024 ** 3 - 5 * 1024 ** 2;
const grant = object({
  url: url(),
  headers: record(string(), string()),
});
const body = discriminatedUnion("action", [
  object({
    action: literal("upload"),
    ...runner,
    threadId: uuid(),
    sourceRunId,
    kind: homeBackupKindSchema,
    bytes: number().int().positive().max(maxObjectBytes),
    sha256,
  }).strict(),
  object({
    action: literal("read"),
    ...runner,
    runId: uuid(),
  }).strict(),
]);

export type HomeBackupRequest = zInfer<typeof body>;

export const runnerHomeBackupsContract = initContract().router({
  access: {
    method: "POST",
    path: "/api/runners/home-backups",
    headers: authHeadersSchema,
    body,
    responses: {
      200: discriminatedUnion("action", [
        object({
          action: literal("upload"),
          ...grant.shape,
        }),
        // An identical or stronger backup for the same source Run already exists.
        object({ action: literal("exists") }),
        object({
          action: literal("read"),
          metadata: object({ sourceRunId }).strict(),
          ...grant.shape,
        }),
      ]),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Publish or read the single private Home backup for a Thread",
  },
});
