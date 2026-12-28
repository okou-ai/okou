import {
  discriminatedUnion,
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

/** Upload-only 404 for a deleted Thread or a superseded source Run. */
export const SESSION_BACKUP_OBSOLETE = "SESSION_BACKUP_OBSOLETE";

const sha256 = string().regex(/^[a-f0-9]{64}$/);
const sourceRunId = uuid();
const runner = {
  profile: string().min(1).max(64),
  runnerId: uuid(),
  heartbeatGeneration: runnerHeartbeatGenerationSchema,
};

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
    bytes: number().int().positive().max(maxObjectBytes),
    sha256,
  }).strict(),
  object({
    action: literal("read"),
    ...runner,
    runId: uuid(),
  }).strict(),
]);

export type SessionBackupRequest = zInfer<typeof body>;

export const runnerSessionBackupsContract = initContract().router({
  access: {
    method: "POST",
    path: "/api/runners/session-backups",
    headers: authHeadersSchema,
    body,
    responses: {
      200: discriminatedUnion("action", [
        object({
          action: literal("upload"),
          ...grant.shape,
        }),
        // A backup for the same source Run already exists.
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
    summary: "Publish or read the single private Session backup for a Thread",
  },
});
