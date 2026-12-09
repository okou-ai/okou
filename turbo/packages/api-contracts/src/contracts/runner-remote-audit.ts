import { boolean, enum as zenum, int, iso, object, uuid } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { runnerHeartbeatGenerationSchema } from "./runner-primitives";

const c = initContract();
export const runnerRemoteAuditContract = c.router({
  record: {
    method: "POST",
    path: "/api/runners/runs/:runId/remote-audit",
    headers: authHeadersSchema,
    pathParams: object({ runId: uuid() }),
    body: object({
      eventId: uuid(),
      accessEventId: uuid().nullable().optional(),
      connectionId: uuid(),
      connectionKind: zenum(["ssh", "vnc"]),
      operation: zenum([
        "ssh.exec",
        "ssh.file",
        "ssh.session",
        "ssh.forwarding",
        "vnc.session.start",
        "vnc.session.close",
        "vnc.capture",
        "vnc.input",
      ]),
      success: boolean(),
      exitCode: int().nonnegative().nullable().optional(),
      sessionId: uuid().nullable(),
      occurredAt: iso.datetime(),
      runnerIdentity: object({
        runnerId: uuid(),
        heartbeatGeneration: runnerHeartbeatGenerationSchema,
      }).strict(),
    }).strict(),
    responses: {
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Persist a bounded official-Runner remote operation receipt",
  },
});
