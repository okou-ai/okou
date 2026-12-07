import { isCanonicalRunnerHostname } from "@okouai/api-contracts/contracts/runner-dispatch";
import { OFFICIAL_RUNNER_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/runner-primitives";
import type { CommittedMemoryArchive } from "@okouai/api-contracts/contracts/webhooks";
import { runnerState } from "@okouai/db/runtime/runner-state";
import { command } from "ccstate";
import { and, asc, desc, eq, gt, ne } from "drizzle-orm";
import { env } from "../../lib/env";
import { singleton } from "../../lib/singleton";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";
import { runnerReuseStateFreshAfter } from "./runner-reuse-preference";

const MAX_PEERS = 2;
const MAX_CANDIDATE_HOSTS = 64;
const MAX_IN_FLIGHT = 2;
const WARM_TIMEOUT_MS = 2000;
const pendingFanouts = singleton(() => {
  return new Set<string>();
});

function selectPeers<T>(peers: readonly T[], versionId: string): readonly T[] {
  if (peers.length <= MAX_PEERS) {
    return peers;
  }
  let hash = 2_166_136_261;
  for (let i = 0; i < versionId.length; i++) {
    hash = Math.imul(hash ^ versionId.charCodeAt(i), 16_777_619);
  }
  const start = (hash >>> 0) % peers.length;
  return [...peers, ...peers].slice(start, start + MAX_PEERS);
}

const warmCommittedMemoryPeersInner$ = command(
  async (
    { get },
    group: string,
    sourceHost: string,
    archive: CommittedMemoryArchive,
    signal: AbortSignal,
  ) => {
    const rows = await get(db$)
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
      .limit(MAX_CANDIDATE_HOSTS);
    signal.throwIfAborted();

    const peers = selectPeers(
      rows.flatMap(({ hostname, runnerId, generation }) => {
        return hostname && isCanonicalRunnerHostname(hostname)
          ? [{ hostname, runnerId, generation }]
          : [];
      }),
      archive.versionId,
    );
    if (peers.length === 0) {
      return;
    }
    const token = `${OFFICIAL_RUNNER_TOKEN_PREFIX}${env("OFFICIAL_RUNNER_SECRET")}`;
    const body = JSON.stringify(archive);
    await Promise.all(
      peers.map(async ({ hostname, runnerId, generation }) => {
        const deadline = AbortSignal.any([
          signal,
          AbortSignal.timeout(WARM_TIMEOUT_MS),
        ]);
        const delivered = await settleIncludingAbort(async () => {
          return await fetch(
            `https://${hostname}/runners/${runnerId}/control/memory-warm`,
            {
              method: "POST",
              redirect: "error",
              cache: "no-store",
              headers: {
                authorization: `Bearer ${token}`,
                "content-type": "application/json",
                "x-okou-runner-heartbeat-generation": String(generation),
              },
              body,
              signal: deadline,
            },
          );
        });
        if (delivered.ok && delivered.value.body) {
          startUntrackedBestEffortCleanup(delivered.value.body.cancel());
        }
      }),
    );
    signal.throwIfAborted();
  },
);

export const warmCommittedMemoryPeers$ = command(
  async (
    { set },
    group: string,
    sourceHost: string,
    archive: CommittedMemoryArchive,
    signal: AbortSignal,
  ) => {
    if (signal.aborted) {
      return;
    }
    const inFlight = pendingFanouts();
    if (inFlight.size >= MAX_IN_FLIGHT || inFlight.has(archive.versionId)) {
      return;
    }
    inFlight.add(archive.versionId);
    await set(
      warmCommittedMemoryPeersInner$,
      group,
      sourceHost,
      archive,
      signal,
    ).finally(() => {
      inFlight.delete(archive.versionId);
    });
  },
);
