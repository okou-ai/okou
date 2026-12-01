import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import { agentRunCallbacks } from "@okouai/db/schema/agent-run-callback";
import { agentRuns } from "@okouai/db/runtime/agent-run";

import { eventConsumerPayload$ } from "../../lib/event-consumer/route";
import { logger } from "../../lib/log";
import { waitUntil } from "../context/wait-until";
import { db$ } from "../external/db";
import { internalRunCallbackKindForRecord } from "../services/internal-run-callback";
import { tapError } from "../utils";
import { sendAgentPhoneRunTyping } from "./agentphone-run-typing.service";

const L = logger("event-consumer:agentphone-typing");

export interface AgentPhoneTypingTarget {
  readonly conversationId: string;
}

function parseAgentPhoneTypingTarget(
  payload: unknown,
): AgentPhoneTypingTarget | undefined {
  if (!payload || typeof payload !== "object") {
    return undefined;
  }

  const data = payload as Record<string, unknown>;
  const conversationId = data.conversationId;
  if (
    (data.channel !== "imessage" && data.channel !== "whatsapp") ||
    typeof conversationId !== "string" ||
    conversationId.length === 0
  ) {
    return undefined;
  }
  return { conversationId };
}

function parseCanonicalAgentPhoneTypingTarget(
  payload: unknown,
): AgentPhoneTypingTarget | undefined {
  if (!payload || typeof payload !== "object") {
    return undefined;
  }
  return parseAgentPhoneTypingTarget(
    (payload as Record<string, unknown>).agentphoneDelivery,
  );
}

export function agentPhoneTypingTargetForCallback(args: {
  readonly internalKind: ReturnType<typeof internalRunCallbackKindForRecord>;
  readonly payload: unknown;
}): AgentPhoneTypingTarget | undefined {
  if (args.internalKind === "chat") {
    return parseCanonicalAgentPhoneTypingTarget(args.payload);
  }
  if (args.internalKind === "agentphone:chat") {
    return parseAgentPhoneTypingTarget(args.payload);
  }
  return undefined;
}

const agentPhoneTypingTargetsForRun$ = command(
  async (
    { get },
    runId: string,
    signal: AbortSignal,
  ): Promise<Map<string, AgentPhoneTypingTarget>> => {
    const db = get(db$);
    const callbacks = await db
      .select({
        internalKind: agentRunCallbacks.internalKind,
        payload: agentRunCallbacks.payload,
      })
      .from(agentRunCallbacks)
      .innerJoin(agentRuns, eq(agentRunCallbacks.runId, agentRuns.id))
      .where(
        and(
          eq(agentRunCallbacks.runId, runId),
          eq(agentRunCallbacks.status, "pending"),
          inArray(agentRuns.status, ["pending", "running"]),
        ),
      );
    signal.throwIfAborted();

    const targets = new Map<string, AgentPhoneTypingTarget>();
    for (const callback of callbacks) {
      const kind = internalRunCallbackKindForRecord(callback);
      const target =
        kind === "chat"
          ? parseCanonicalAgentPhoneTypingTarget(callback.payload)
          : kind === "agentphone:chat"
            ? parseAgentPhoneTypingTarget(callback.payload)
            : undefined;
      if (target) {
        targets.set(target.conversationId, target);
      }
    }
    return targets;
  },
);

export const hasAgentPhoneTypingTargetForRun$ = command(
  async ({ set }, runId: string, signal: AbortSignal): Promise<boolean> => {
    const targets = await set(agentPhoneTypingTargetsForRun$, runId, signal);
    return targets.size > 0;
  },
);

export const refreshAgentPhoneTypingForRun$ = command(
  async ({ set }, runId: string, signal: AbortSignal): Promise<void> => {
    const targets = await set(agentPhoneTypingTargetsForRun$, runId, signal);
    for (const target of targets.values()) {
      await sendAgentPhoneRunTyping(
        { conversationId: target.conversationId, phase: "refresh", runId },
        signal,
      );
      signal.throwIfAborted();
    }
  },
);

export const refreshAgentPhoneTypingEvents$ = command(
  ({ get, set }, signal: AbortSignal): RefreshResponse => {
    const payload = get(eventConsumerPayload$);
    signal.throwIfAborted();

    const backgroundSignal = new AbortController().signal;
    waitUntil(
      tapError(
        set(refreshAgentPhoneTypingForRun$, payload.runId, backgroundSignal),
        (error) => {
          L.debug("Failed to refresh AgentPhone typing from events", {
            runId: payload.runId,
            batch: payload.events.length,
            error,
          });
        },
      ),
    );

    return { status: 200, body: { scheduled: true } };
  },
);

interface RefreshResponse {
  readonly status: 200;
  readonly body: { readonly scheduled: true };
}
