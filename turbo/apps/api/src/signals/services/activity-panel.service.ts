import { threadActivityChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { publishChatDatabaseSignal$ } from "../external/realtime";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { openRouterKey$ } from "./openrouter-key";
import type { RunActivity } from "@okouai/api-contracts/validators/run-diagnostics";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { activityExcerpt } from "../../lib/run-activity";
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
import { writeDb$ } from "../external/db";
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

    const result = await settleIncludingAbort(
      set(
        generatePlan$,
        owner,
        { message: row.message, entries, prior },
        signal,
      ),
    );
    signal.throwIfAborted();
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
    const [changed] = await write;
    signal.throwIfAborted();
    if (changed && !row.hidden) {
      await set(
        publishChatDatabaseSignal$,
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
    { get, set },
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
    const key = await get(openRouterKey$);
    signal.throwIfAborted();
    if (!key) {
      return null;
    }
    const tasks = await generateActivityTasks(
      key,
      {
        goal: activityExcerpt(
          message ? projectUserMessage(message).agentPrompt.trim() : "",
        ),
        previous: prior?.panel.tasks,
        events: evidence(entries),
      },
      signal,
    );
    signal.throwIfAborted();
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
