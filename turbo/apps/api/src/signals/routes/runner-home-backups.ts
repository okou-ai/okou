import { runnerHomeBackupsContract } from "@okouai/api-contracts/contracts/runner-home-backups";
import { command } from "ccstate";
import { httpError } from "../../lib/error";
import { isOfficialRunnerAuthorization } from "../auth/runner-auth";
import { authorization$, setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { accessHomeBackup$ } from "../services/home-backup.service";

const body$ = bodyResultOf(runnerHomeBackupsContract.access);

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
  return set(accessHomeBackup$, body.data, signal);
});

export const runnerHomeBackupRoutes: readonly RouteEntry[] = [
  { route: runnerHomeBackupsContract.access, handler: access$ },
];
