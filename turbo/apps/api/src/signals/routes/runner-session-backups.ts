import { runnerSessionBackupsContract } from "@okouai/api-contracts/contracts/runner-session-backups";
import { command } from "ccstate";
import { httpError } from "../../lib/error";
import { isOfficialRunnerAuthorization } from "../auth/runner-auth";
import { authorization$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { accessSessionBackup$ } from "../services/session-backup.service";

const body$ = bodyResultOf(runnerSessionBackupsContract.access);

const access$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  if (!isOfficialRunnerAuthorization(get(authorization$))) {
    return httpError(401, "UNAUTHORIZED", "Authentication required");
  }
  const body = await get(body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  return set(accessSessionBackup$, body.data, signal);
});

export const runnerSessionBackupRoutes: readonly RouteEntry[] = [
  { route: runnerSessionBackupsContract.access, handler: access$ },
];
