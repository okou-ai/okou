import { openRouterKey$ } from "./openrouter-key";
import type {
  ActivityCursor,
  RunActivity,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { activityExcerpt } from "../../lib/run-activity";
import { resolveRunnerControlTarget } from "../external/runner-control";
import { fetchRunnerActivitySnapshot } from "./chat-activity-summary.service";
import { canonicalChatEventUserMessage } from "./canonical-chat-event-read.service";
import { projectUserMessage } from "./chat-user-message.service";
import type { RunActivityEntries } from "@okouai/db/jsonb-contracts/run-activity";
import { command } from "ccstate";
import { and, eq, isNull, sql } from "drizzle-orm";
import { object, string } from "zod";
import { generateActivityTasks } from "../external/activity-tasks";
import { lastThreadRunMeta as meta } from "@okouai/db/schema/last-thread-run-meta";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import type { SandboxAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import { safeJsonParse, settleIncludingAbort } from "../utils";

const toolInput = object({
  description: string().optional(),
});

// Do not forward command lines, raw results or account identifiers to the model.
function evidence(entries: RunActivityEntries) {
  const calls = new Map<string, number>();
  return entries.map((e, index) => {
    if (e.kind === "message") {
      return { kind: e.kind, text: e.excerpt };
    }
    if (e.kind === "tool") {
      if (e.callId) {
        calls.set(e.callId, index);
      }
      const input = toolInput.safeParse(safeJsonParse(e.excerpt)).data;
      return {
        kind: e.kind,
        id: index,
        name: e.name,
        description: input?.description?.slice(0, 160),
      };
    }
    const code =
      /(?:^|\n)(?:Command exited with code |Exit code[: ]+|Process exited with code )(\d+)\b/iu.exec(
        e.excerpt,
      )?.[1];
    return {
      kind: e.kind,
      call: calls.get(e.callId),
      exitCode: code === undefined ? undefined : Number(code),
    };
  });
}

const tasks$ = command(
  async (
    { get },
    goal: string,
    entries: RunActivityEntries,
    previous: Pick<ActivityCursor, "panel" | "applied"> | undefined,
    signal: AbortSignal,
  ) => {
    const key = await get(openRouterKey$);
    signal.throwIfAborted();
    if (!key) {
      return null;
    }
    const boundary =
      entries.findIndex((e) => {
        return (
          previous?.applied &&
          e.sequence === previous.applied.sequence &&
          e.index === previous.applied.index
        );
      }) + 1;
    const start = Math.max(0, boundary - 8);
    const events = evidence(entries.slice(start));
    const result = await settleIncludingAbort(
      generateActivityTasks(
        key,
        {
          goal,
          previous: previous?.panel.tasks,
          context: events.slice(0, boundary - start),
          events: events.slice(boundary - start),
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    return result.ok ? result.value : null;
  },
);

export const readSandboxActivity$ = command(
  async (
    { get, set },
    identity: { runId: string; userId: string; orgId: string },
    {
      previous,
      nativePlan,
    }: { previous?: ActivityCursor; nativePlan: boolean },
    signal: AbortSignal,
  ) => {
    const run = activeAgentRuns;
    const [row] = await get(db$)
      .select({
        runnerId: run.runnerId,
        hostname: run.runnerHostname,
        heartbeatGeneration: run.runnerHeartbeatGeneration,
        group: run.runnerGroup,
        message: canonicalChatEventUserMessage(),
      })
      .from(run)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.id, run.runId),
          eq(chatEvents.chatThreadId, run.chatThreadId),
        ),
      )
      .where(
        and(
          eq(run.runId, identity.runId),
          eq(run.orgId, identity.orgId),
          eq(run.userId, identity.userId),
          eq(run.status, "running"),
        ),
      );
    signal.throwIfAborted();
    const target = row?.group?.startsWith("vm0/")
      ? resolveRunnerControlTarget(row)
      : null;
    if (!target || !row) {
      return null;
    }
    const snapshot = await fetchRunnerActivitySnapshot(
      identity.runId,
      target,
      signal,
    );
    const last = snapshot?.entries.at(-1);
    if (!snapshot || !last) {
      return null;
    }
    if (
      previous?.revision === snapshot.revision &&
      previous.nativePlan === nativePlan
    ) {
      return null;
    }
    const tasks = nativePlan
      ? []
      : await set(
          tasks$,
          activityExcerpt(
            row.message
              ? projectUserMessage(row.message).agentPrompt.trim()
              : "",
          ),
          snapshot.entries,
          previous,
          signal,
        );
    return nextCursor(snapshot, nativePlan, last, previous, tasks);
  },
);

function nextCursor(
  { revision }: { revision: string },
  nativePlan: boolean,
  last: RunActivityEntries[number],
  previous: ActivityCursor | undefined,
  tasks: ActivityCursor["panel"]["tasks"] | null,
): ActivityCursor {
  // Never resubmit an unchanged snapshot after a failed inference. Keep
  // unapplied evidence for the next change. Native plans need no inference.
  return {
    revision,
    nativePlan,
    applied: nativePlan
      ? null
      : tasks
        ? { sequence: last.sequence, index: last.index }
        : (previous?.applied ?? null),
    panel: {
      tasks: tasks ?? previous?.panel.tasks ?? [],
      // Preserve the cursor shape for deployed publishers. Live resources
      // belong to the Guest and never enter task inference.
      connectors: [],
      connections: [],
    },
  };
}

// Completion sets both timestamps to the same instant. Advance updatedAt
// exactly once, before paying for inference. Failures leave activity null.
export const finalizeActivity$ = command(
  async (
    { set },
    auth: SandboxAuth,
    entries: RunActivityEntries,
    prior: RunActivity | undefined,
    signal: AbortSignal,
  ) => {
    if (!auth.threadId || !entries.length) {
      return;
    }
    const db = set(writeDb$);
    const owner = and(
      eq(meta.chatThreadId, auth.threadId),
      eq(meta.lastRunId, auth.runId),
      eq(meta.orgId, auth.orgId),
      eq(meta.userId, auth.userId),
    );
    const claim = db.$with("final_activity").as(
      db
        .update(meta)
        .set({
          updatedAt: sql`greatest(timezone('UTC', clock_timestamp()), ${meta.completedAt} + interval '1 microsecond')`,
        })
        .where(
          and(
            owner,
            eq(meta.updatedAt, meta.completedAt),
            isNull(meta.activity),
          ),
        )
        .returning({ threadId: meta.chatThreadId, runId: meta.lastRunId }),
    );
    const [claimed] = await db
      .with(claim)
      .select({ message: canonicalChatEventUserMessage() })
      .from(claim)
      .leftJoin(
        chatEvents,
        and(
          eq(chatEvents.id, claim.runId),
          eq(chatEvents.chatThreadId, claim.threadId),
        ),
      );
    signal.throwIfAborted();
    if (!claimed) {
      return;
    }
    const flags = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    if (!isFeatureEnabled(FeatureSwitchKey.ChatRunActivity, flags)) {
      return;
    }
    const tasks = await set(
      tasks$,
      activityExcerpt(
        claimed.message
          ? projectUserMessage(claimed.message).agentPrompt.trim()
          : "",
      ),
      entries,
      prior ? { panel: prior.panel, applied: null } : undefined,
      signal,
    );
    if (!tasks) {
      return;
    }
    // Another Run can finish during the model request.
    await db
      .update(meta)
      .set({
        activity: {
          subagents: prior?.subagents,
          runId: auth.runId,
          panel: {
            connectors: prior?.panel.connectors ?? [],
            connections: prior?.panel.connections ?? [],
            tasks,
          },
        },
      })
      .where(owner);
    signal.throwIfAborted();
  },
);
