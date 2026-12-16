import type { ActivityCursor } from "@okouai/api-contracts/validators/run-diagnostics";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { activityExcerpt } from "../../lib/run-activity";
import { resolveRunnerControlTarget } from "../external/runner-control";
import { fetchRunnerActivitySnapshot } from "./chat-activity-summary.service";
import { canonicalChatEventUserMessage } from "./canonical-chat-event-read.service";
import { projectUserMessage } from "./chat-user-message.service";
import { AUTO_RUN_KEY_VENDOR } from "@okouai/core/auto-run-model";
import type { RunActivityEntries } from "@okouai/db/jsonb-contracts/run-activity";
import { builtInModelKeys } from "@okouai/db/schema/built-in-model-key";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { object, string } from "zod";
import { generateActivityTasks } from "../external/activity-tasks";
import { db$ } from "../external/db";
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
    previous: ActivityCursor | undefined,
    signal: AbortSignal,
  ) => {
    const [key] = await get(db$)
      .select({ key: builtInModelKeys.apiKey })
      .from(builtInModelKeys)
      .where(eq(builtInModelKeys.vendor, AUTO_RUN_KEY_VENDOR))
      .limit(1);
    signal.throwIfAborted();
    if (!key?.key) {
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
        key.key,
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
