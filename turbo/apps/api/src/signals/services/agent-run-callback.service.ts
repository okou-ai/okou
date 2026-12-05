import { agentRuns } from "@okouai/db/runtime/agent-run";
import { agentRunCallbacks } from "@okouai/db/runtime/agent-run-callback";
import { command } from "ccstate";
import { and, eq, gt, inArray } from "drizzle-orm";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { handleChatInternalCallback$ } from "./internal-chat-run-callback.service";
import {
  inlineChatDeliveryCallbackKinds,
  terminalRunCallbackKinds,
  workflowAutomationRunCallbackKinds,
  type InternalRunCallbackDispatchResult,
  type InternalRunCallbackEnvelope,
  type TerminalRunCallbackKind,
} from "./internal-run-callback";
import { handleWorkflowAutomationInternalCallback$ } from "./workflow-automation-run-callback.service";

const L = logger("AgentRunCallback");

interface DispatchResult {
  readonly callbackId: string;
  readonly success: boolean;
  readonly error?: string;
}

export interface PreloadedTerminalChatCallback {
  readonly id: string;
  readonly payload: unknown;
  readonly runStatus: string;
}

interface DispatchRunCallbacksInput {
  readonly runId: string;
  readonly preloadedChatCallback?: PreloadedTerminalChatCallback;
  readonly skipChatCallback?: boolean;
}

interface TerminalRunCallback {
  readonly kind: TerminalRunCallbackKind;
  readonly envelope: InternalRunCallbackEnvelope;
}

const dispatchInternalCallback$ = command(
  async (
    { set },
    { kind, envelope }: TerminalRunCallback,
    signal: AbortSignal,
  ): Promise<InternalRunCallbackDispatchResult> => {
    switch (kind) {
      case "chat": {
        return await set(
          handleChatInternalCallback$,
          { callback: envelope },
          signal,
        );
      }
      case "workflow-automation:cron":
      case "workflow-automation:loop": {
        return await set(
          handleWorkflowAutomationInternalCallback$,
          { kind, callback: envelope },
          signal,
        );
      }
    }
  },
);

type InternalCallbackDeliveryStage =
  | { readonly stage: "delivered" }
  | { readonly stage: "failed"; readonly error: string };

/** Each callback gets one attempt; a lost or failed attempt is never retried. */
const claimInternalCallbackAttempt$ = command(
  async (
    { set },
    callbackId: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const claimed = await set(writeDb$)
      .update(agentRunCallbacks)
      .set({ attempts: 1, lastAttemptAt: nowDate() })
      .where(
        and(
          eq(agentRunCallbacks.id, callbackId),
          eq(agentRunCallbacks.status, "pending"),
          eq(agentRunCallbacks.attempts, 0),
        ),
      )
      .returning({ id: agentRunCallbacks.id });
    signal.throwIfAborted();
    return claimed.length > 0;
  },
);

const recordInternalCallbackDelivery$ = command(
  async (
    { set },
    callbackId: string,
    delivery: InternalCallbackDeliveryStage,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    switch (delivery.stage) {
      case "delivered": {
        await db
          .update(agentRunCallbacks)
          .set({ status: "delivered", deliveredAt: nowDate() })
          .where(eq(agentRunCallbacks.id, callbackId));
        signal.throwIfAborted();
        break;
      }
      case "failed": {
        await db
          .update(agentRunCallbacks)
          .set({ status: "failed", lastError: delivery.error })
          .where(eq(agentRunCallbacks.id, callbackId));
        signal.throwIfAborted();
        break;
      }
    }
  },
);

const dispatchSingleInternalCallback$ = command(
  async (
    { set },
    callback: TerminalRunCallback,
    signal: AbortSignal,
  ): Promise<DispatchResult | null> => {
    const { callbackId, runId } = callback.envelope;
    const claimed = await set(
      claimInternalCallbackAttempt$,
      callbackId,
      signal,
    );
    signal.throwIfAborted();
    if (!claimed) {
      return null;
    }

    const responseResult = await settle(
      set(dispatchInternalCallback$, callback, signal),
    );
    signal.throwIfAborted();

    if (!responseResult.ok) {
      const errorMessage =
        responseResult.error instanceof Error
          ? responseResult.error.message
          : "Unknown error";
      await set(
        recordInternalCallbackDelivery$,
        callbackId,
        { stage: "failed", error: errorMessage },
        signal,
      );
      signal.throwIfAborted();
      L.error("Internal callback dispatch threw", {
        callbackId,
        runId,
        error: responseResult.error,
      });
      return { callbackId, success: false, error: errorMessage };
    }

    if (!responseResult.value.success) {
      await set(
        recordInternalCallbackDelivery$,
        callbackId,
        { stage: "failed", error: responseResult.value.error },
        signal,
      );
      signal.throwIfAborted();
      L.warn("Internal callback dispatch failed", {
        callbackId,
        runId,
        error: responseResult.value.error,
      });
      return {
        callbackId,
        success: false,
        error: responseResult.value.error,
      };
    }

    await set(
      recordInternalCallbackDelivery$,
      callbackId,
      { stage: "delivered" },
      signal,
    );
    signal.throwIfAborted();
    return { callbackId, success: true };
  },
);

export const failPendingInlineOnlyDeliveryCallbacksForDeletedThread$ = command(
  async ({ set }, runId: string, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    await db
      .update(agentRunCallbacks)
      .set({
        status: "failed",
        lastError: "Chat thread was deleted before inline callback delivery",
      })
      .where(
        and(
          eq(agentRunCallbacks.runId, runId),
          eq(agentRunCallbacks.status, "pending"),
          inArray(
            agentRunCallbacks.internalKind,
            inlineChatDeliveryCallbackKinds,
          ),
        ),
      );
    signal.throwIfAborted();
  },
);

/**
 * A claimed attempt that never recorded an outcome was interrupted. It is
 * closed as failed, never resent, so the quiet Run can still be deleted.
 */
export const failInterruptedCallbackAttempts$ = command(
  async ({ set }, runId: string, signal: AbortSignal): Promise<void> => {
    const interrupted = await set(writeDb$)
      .update(agentRunCallbacks)
      .set({
        status: "failed",
        lastError: "Callback delivery attempt was interrupted",
      })
      .where(
        and(
          eq(agentRunCallbacks.runId, runId),
          eq(agentRunCallbacks.status, "pending"),
          gt(agentRunCallbacks.attempts, 0),
        ),
      )
      .returning({ id: agentRunCallbacks.id });
    signal.throwIfAborted();
    if (interrupted.length > 0) {
      L.warn("Closed interrupted callback attempts", {
        runId,
        interruptedAttempts: interrupted.length,
      });
    }
  },
);

export const dispatchRunCallbacks$ = command(
  async (
    { get, set },
    {
      runId,
      preloadedChatCallback,
      skipChatCallback,
    }: DispatchRunCallbacksInput,
    signal: AbortSignal,
  ): Promise<DispatchResult[]> => {
    const callbacks = preloadedChatCallback
      ? [
          {
            id: preloadedChatCallback.id,
            internalKind: "chat" as const,
            payload: preloadedChatCallback.payload,
            runStatus: preloadedChatCallback.runStatus,
          },
        ]
      : await get(db$)
          .select({
            id: agentRunCallbacks.id,
            internalKind: agentRunCallbacks.internalKind,
            payload: agentRunCallbacks.payload,
            runStatus: agentRuns.status,
          })
          .from(agentRunCallbacks)
          .innerJoin(agentRuns, eq(agentRuns.id, agentRunCallbacks.runId))
          .where(
            and(
              eq(agentRunCallbacks.runId, runId),
              eq(agentRunCallbacks.status, "pending"),
              inArray(
                agentRunCallbacks.internalKind,
                skipChatCallback
                  ? workflowAutomationRunCallbackKinds
                  : terminalRunCallbackKinds,
              ),
            ),
          );
    signal.throwIfAborted();

    const results: DispatchResult[] = [];
    for (const callback of callbacks) {
      const kind = terminalRunCallbackKinds.find((candidate) => {
        return candidate === callback.internalKind;
      });
      if (kind === undefined) {
        throw new Error(
          "Terminal callback selection returned an unsupported kind",
        );
      }
      const result = await set(
        dispatchSingleInternalCallback$,
        {
          kind,
          envelope: {
            callbackId: callback.id,
            runId,
            status: callback.runStatus === "completed" ? "completed" : "failed",
            payload: callback.payload,
          },
        },
        signal,
      );
      signal.throwIfAborted();
      if (result) {
        results.push(result);
      }
    }
    return results;
  },
);
