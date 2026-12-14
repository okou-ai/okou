import type { CommittedMemoryArchive } from "@okouai/api-contracts/contracts/webhooks";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  memberMemories,
  memoryVersionLineage,
  memoryVersions,
} from "@okouai/db/schema/member-memory";
import { runnerState } from "@okouai/db/runtime/runner-state";
import { command } from "ccstate";
import { and, asc, desc, eq, gt, ne, notExists } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { env } from "../../lib/env";
import { singleton } from "../../lib/singleton";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  fetchRunnerControl,
  resolveRunnerControlTarget,
} from "../external/runner-control";
import { generatePresignedGetUrl } from "../external/s3";
import {
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";
import type { MemoryPublication, MemoryWarmSource } from "./member-memory";
import {
  memberMemoryOwnerCondition,
  memberMemoryRevisionCondition,
} from "./member-memory-head.service";
import { runnerReuseStateFreshAfter } from "./runner-reuse-preference";

const MAX_PEERS = 2;
const MAX_CANDIDATE_HOSTS = 64;
const MAX_IN_FLIGHT = 2;
const WARM_TIMEOUT_MS = 2000;
const pendingFanouts = singleton(() => {
  return new Set<string>();
});

/** Both the publishing host and peers may only warm the Run's current,
 * changed Memory revision once the active slot has been released. */
export const readCommittedMemoryArchive$ = command(
  async (
    { get },
    owner: MemoryPublication,
    signal: AbortSignal,
  ): Promise<CommittedMemoryArchive | undefined> => {
    const [archive] = await get(db$)
      .select({
        versionId: memoryVersions.id,
        archiveSize: memoryVersions.archiveSize,
        objectPrefix: memoryVersions.objectPrefix,
      })
      .from(memberMemories)
      .innerJoin(memoryVersions, memberMemoryRevisionCondition)
      .innerJoin(
        memoryVersionLineage,
        and(
          eq(memoryVersionLineage.runId, owner.runId),
          eq(memoryVersionLineage.memoryId, memberMemories.id),
          eq(memoryVersionLineage.versionId, memoryVersions.id),
        ),
      )
      .where(
        and(
          memberMemoryOwnerCondition(owner),
          notExists(
            new QueryBuilder()
              .select({ runId: activeAgentRuns.runId })
              .from(activeAgentRuns)
              .where(eq(activeAgentRuns.runId, owner.runId)),
          ),
          // A recreated empty revision can have a nonzero gzip header.
          gt(memoryVersions.fileCount, 0),
          gt(memoryVersions.archiveSize, 0),
          ne(memoryVersionLineage.parentVersionId, memoryVersions.id),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!archive) {
      return undefined;
    }

    const archiveUrl = await get(
      generatePresignedGetUrl(
        env("R2_USER_STORAGES_BUCKET_NAME"),
        `${archive.objectPrefix}/archive.tar.gz`,
        undefined,
        true,
      ),
    );
    signal.throwIfAborted();
    const { versionId, archiveSize } = archive;
    return { versionId, archiveSize, archiveUrl };
  },
);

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

const sendMemoryWarm$ = command(
  async ({ get, set }, source: MemoryWarmSource, signal: AbortSignal) => {
    const archive = await set(readCommittedMemoryArchive$, source, signal);
    if (!archive) {
      return;
    }
    const rows = await get(db$)
      .selectDistinctOn([runnerState.runnerHostname], {
        hostname: runnerState.runnerHostname,
        runnerId: runnerState.runnerId,
        heartbeatGeneration: runnerState.heartbeatGeneration,
      })
      .from(runnerState)
      .where(
        and(
          eq(runnerState.runnerGroup, source.runnerGroup),
          eq(runnerState.mode, "running"),
          eq(runnerState.ingressServiceActive, true),
          gt(runnerState.heartbeatGeneration, 0),
          gt(runnerState.lastSeenAt, runnerReuseStateFreshAfter(nowDate())),
          ne(runnerState.runnerHostname, source.runnerHostname),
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
      rows.flatMap((row) => {
        const target = resolveRunnerControlTarget(row);
        return target ? [target] : [];
      }),
      archive.versionId,
    );
    if (peers.length === 0) {
      return;
    }
    const secret = env("OFFICIAL_RUNNER_SECRET");
    const body = JSON.stringify(archive);
    await Promise.all(
      peers.map(async (target) => {
        const delivered = await settleIncludingAbort(() => {
          return fetchRunnerControl(
            target,
            {
              path: "memory-warm",
              method: "POST",
              secret,
              timeoutMs: WARM_TIMEOUT_MS,
              body,
            },
            signal,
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
  async ({ set }, source: MemoryWarmSource, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    const inFlight = pendingFanouts();
    if (inFlight.size >= MAX_IN_FLIGHT || inFlight.has(source.runId)) {
      return;
    }
    inFlight.add(source.runId);
    await set(sendMemoryWarm$, source, signal).finally(() => {
      inFlight.delete(source.runId);
    });
  },
);
