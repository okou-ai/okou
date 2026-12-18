import { threadActivityChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { publishChatDatabaseSignal } from "../external/realtime";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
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
import { and, eq, inArray, isNotNull, sql } from "drizzle-orm";
import { object, string } from "zod";
import { generateActivityTasks } from "../external/activity-tasks";
import { lastThreadRunMeta as meta } from "@okouai/db/schema/last-thread-run-meta";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { sandboxNodeSources } from "./run-execution-defaults";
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

interface ActivityOwner {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
  readonly terminal: boolean;
}

// Both publishers send the same bounded evidence. Live calls have a workload
// credential and must still own a running slot. The Guest's completion call
// has a run-control credential and uses the terminal row instead.
export const updateActivity$ = command(
  async (
    { set },
    owner: ActivityOwner,
    entries: RunActivityEntries,
    prior: RunActivity | undefined,
    signal: AbortSignal,
  ) => {
    const { runId, userId, orgId, threadId, terminal } = owner;
    const db = set(writeDb$);
    const terminalOwner = and(
      eq(meta.chatThreadId, threadId),
      eq(meta.lastRunId, runId),
      eq(meta.orgId, orgId),
      eq(meta.userId, userId),
    );
    const run = activeAgentRuns;
    const runningOwner = and(
      eq(run.runId, runId),
      eq(run.chatThreadId, threadId),
      eq(run.orgId, orgId),
      eq(run.userId, userId),
      eq(run.status, "running"),
      inArray(run.triggerSource, [...sandboxNodeSources]),
      isNotNull(run.runnerId),
      isNotNull(run.runnerHeartbeatGeneration),
    );
    const [row] = await db
      .select({
        message: canonicalChatEventUserMessage(),
        hidden: chatThreads.hidden,
      })
      .from(chatEvents)
      .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
      .innerJoin(terminal ? meta : run, terminal ? terminalOwner : runningOwner)
      .where(
        and(eq(chatEvents.id, runId), eq(chatEvents.chatThreadId, threadId)),
      );
    signal.throwIfAborted();
    if (!row) {
      return null;
    }

    // eslint-disable-next-line api/signal-check-await -- A failed or timed-out inference must clear the saved activity before returning.
    const result = await settleIncludingAbort(
      set(
        generatePlan$,
        owner,
        { message: row.message, entries, prior },
        signal,
      ),
    );
    const activity = result.ok ? result.value : null;
    const values = {
      activity: activity ? { ...activity, runId } : null,
      updatedAt: sql`timezone('UTC', clock_timestamp())`,
    };
    // Live writes preserve the last completed run's routing metadata.
    const fields = { threadId: meta.chatThreadId };
    const write = terminal
      ? db.update(meta).set(values).where(terminalOwner).returning(fields)
      : db
          .insert(meta)
          .values({ chatThreadId: threadId, userId, orgId, ...values })
          .onConflictDoUpdate({ target: meta.chatThreadId, set: values })
          .returning(fields);
    // eslint-disable-next-line api/signal-check-await -- Notify other viewers of a committed change even if this publisher disconnected.
    const [changed] = await write;
    if (changed && !row.hidden) {
      await publishChatDatabaseSignal(
        { userId, orgId },
        threadActivityChangedEvent(threadId),
      );
    }
    signal.throwIfAborted();
    return activity;
  },
);

const generatePlan$ = command(
  async (
    { set },
    owner: ActivityOwner,
    {
      message,
      entries,
      prior,
    }: {
      message: UserMessageDocument | null;
      entries: RunActivityEntries;
      prior: RunActivity | undefined;
    },
    signal: AbortSignal,
  ) => {
    if (!entries.length) {
      return null;
    }
    const flags = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    signal.throwIfAborted();
    if (!isFeatureEnabled(FeatureSwitchKey.ChatRunActivity, flags)) {
      return null;
    }
    const tasks = await set(
      tasks$,
      activityExcerpt(
        message ? projectUserMessage(message).agentPrompt.trim() : "",
      ),
      entries,
      prior ? { panel: prior.panel, applied: null } : undefined,
      signal,
    );
    if (!tasks) {
      return null;
    }
    return {
      subagents: prior?.subagents,
      panel: {
        connectors: prior?.panel.connectors ?? [],
        connections: prior?.panel.connections ?? [],
        tasks,
      },
    };
  },
);
