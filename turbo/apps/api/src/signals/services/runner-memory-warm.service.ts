import { isCanonicalRunnerHostname } from "@okouai/api-contracts/contracts/runner-dispatch";
import { OFFICIAL_RUNNER_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/runner-primitives";
import { runnerState } from "@okouai/db/runtime/runner-state";
import { command } from "ccstate";
import { and, asc, desc, eq, gt, ne } from "drizzle-orm";
import { env } from "../../lib/env";
import { singleton } from "../../lib/singleton";
import { nowDate } from "../../lib/time";
import { waitUntil } from "../context/wait-until";
import { db$ } from "../external/db";
import { settleIncludingAbort } from "../utils";
import { runnerReuseStateFreshAfter } from "./runner-reuse-preference";

const MAX_PEERS = 2;
const MAX_IN_FLIGHT = 2;
const WARM_TIMEOUT_MS = 2000;
const pendingFanouts = singleton(() => {
  return new Set<string>();
});

interface MemoryArchive {
  readonly versionId: string;
  readonly archiveSize: number;
  readonly archiveUrl: string;
}

export const scheduleCommittedMemoryFanout$ = command(
  ({ get }, group: string, sourceHost: string, archive: MemoryArchive) => {
    const inFlight = pendingFanouts();
    if (inFlight.size >= MAX_IN_FLIGHT || inFlight.has(archive.versionId)) {
      return;
    }
    inFlight.add(archive.versionId);
    waitUntil(
      settleIncludingAbort(async () => {
        const peers = await get(db$)
          .selectDistinctOn([runnerState.runnerHostname], {
            hostname: runnerState.runnerHostname,
            runnerId: runnerState.runnerId,
            generation: runnerState.heartbeatGeneration,
          })
          .from(runnerState)
          .where(
            and(
              eq(runnerState.runnerGroup, group),
              eq(runnerState.mode, "running"),
              eq(runnerState.ingressServiceActive, true),
              gt(runnerState.heartbeatGeneration, 0),
              gt(runnerState.lastSeenAt, runnerReuseStateFreshAfter(nowDate())),
              ne(runnerState.runnerHostname, sourceHost),
            ),
          )
          .orderBy(
            asc(runnerState.runnerHostname),
            desc(runnerState.lastSeenAt),
            asc(runnerState.runnerId),
          )
          .limit(MAX_PEERS);

        if (peers.length === 0) {
          return;
        }
        const token = `${OFFICIAL_RUNNER_TOKEN_PREFIX}${env("OFFICIAL_RUNNER_SECRET")}`;
        const body = JSON.stringify(archive);
        await Promise.allSettled(
          peers.map(async ({ hostname, runnerId, generation }) => {
            if (!hostname || !isCanonicalRunnerHostname(hostname)) {
              return;
            }
            const url = `https://${hostname}/runners/${runnerId}/control/memory-warm`;
            const response = await fetch(url, {
              method: "POST",
              redirect: "error",
              cache: "no-store",
              headers: {
                authorization: `Bearer ${token}`,
                "content-type": "application/json",
                "x-okou-runner-heartbeat-generation": String(generation),
              },
              body,
              signal: AbortSignal.timeout(WARM_TIMEOUT_MS),
            });
            await response.body?.cancel();
          }),
        );
      }).finally(() => {
        inFlight.delete(archive.versionId);
      }),
    );
  },
);
